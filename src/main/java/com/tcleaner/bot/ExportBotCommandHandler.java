package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.dto.FeedbackRequest;
import com.tcleaner.dashboard.service.FeedbackService;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;

@Component
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class ExportBotCommandHandler {

    private static final Logger log = LoggerFactory.getLogger(ExportBotCommandHandler.class);

    private static final LocalTime END_OF_DAY = LocalTime.of(23, 59, 59);
    private static final Set<String> EXPORTABLE_CHAT_TYPES = Set.of("group", "supergroup", "channel");

    private final ExportJobProducer jobProducer;
    private final BotMessenger messenger;
    private final BotI18n i18n;
    private final BotKeyboards keyboards;
    private final BotSessionRegistry sessionRegistry;
    private final BotUserUpserter userUpserter;
    private final QueueDisplayBuilder queueDisplayBuilder;
    private final ChatEligibilityService chatEligibilityService;
    @Autowired
    private FeedbackService feedback;

    public ExportBotCommandHandler(
            ExportJobProducer jobProducer,
            BotMessenger messenger,
            BotI18n i18n,
            BotKeyboards keyboards,
            BotSessionRegistry sessionRegistry,
            BotUserUpserter userUpserter,
            QueueDisplayBuilder queueDisplayBuilder
    ) {
        this(jobProducer, messenger, i18n, keyboards, sessionRegistry, userUpserter,
                queueDisplayBuilder, new ChatEligibilityService());
    }

    @Autowired
    public ExportBotCommandHandler(
            ExportJobProducer jobProducer,
            BotMessenger messenger,
            BotI18n i18n,
            BotKeyboards keyboards,
            BotSessionRegistry sessionRegistry,
            BotUserUpserter userUpserter,
            QueueDisplayBuilder queueDisplayBuilder,
            ChatEligibilityService chatEligibilityService
    ) {
        this.jobProducer = jobProducer;
        this.messenger = messenger;
        this.i18n = i18n;
        this.keyboards = keyboards;
        this.sessionRegistry = sessionRegistry;
        this.userUpserter = userUpserter;
        this.queueDisplayBuilder = queueDisplayBuilder;
        this.chatEligibilityService = chatEligibilityService;
    }

    void handleMessageText(long chatId, long userId, String text, BotWorkAdmission admission) {
        handleMessageText(chatId, userId, text, admission, null);
    }

    void handleMessageText(long chatId, long userId, String text, BotWorkAdmission admission, Integer inputId) {
        if (text.matches("(?s)^/start(?:\\s.*)?$")) {
            resetSession(userId);
            handleStart(chatId, userId);
        } else if (text.matches("(?s)^/settings(?:\\s.*)?$")) {
            resetSession(userId);
            handleSettings(chatId, userId);
        } else if (text.matches("(?s)^/feedback(?:\\s.*)?$")) {
            handleFeedback(chatId, userId, text.substring("/feedback".length()).strip());
        } else {
            UserSession session = getSession(userId);
            boolean retire = inputId != null && inputId > 0 && session.panelId() > 0
                    && inputId != session.panelId() && switch (session.getState()) {
                case AWAITING_TARGET -> BotInputParser.standaloneTarget(text);
                case AWAITING_FROM_DATE, AWAITING_TO_DATE -> text.matches("[0-9]{2}[.][0-9]{2}[.][0-9]{4}");
                default -> false;
            };
            // Decide where the response belongs before rendering any part of it.
            if (inputId != null && inputId > 0 && inputId != session.panelId()
                    && !(retire && messenger.deleteSensitiveMessage(chatId, inputId))) {
                session.detachPanel();
            }
            handleTextInput(chatId, userId, text, admission);
        }
    }

    void promptFeedback(long chatId, long userId, int messageId) {
        promptSupport(chatId, userId, messageId, BotKeyboards.SETTINGS_BACK, UserSession.GENERAL_SUPPORT);
    }

    int promptSupport(long chatId, long userId, int messageId, String back) {
        return promptSupport(chatId, userId, messageId, back, "billing:support");
    }

    private int promptSupport(long chatId, long userId, int messageId, String back, String action) {
        BotLanguage lang = resolveLanguage(userId);
        UserSession session = getSession(userId);
        if (messageId <= 0 || session.panelId() != messageId
                || session.getState() != UserSession.State.AWAITING_DATE_CHOICE) resetSession(userId);
        var keyboard = InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(
                InlineKeyboardButton.builder().text(i18n.msg(lang, "bot.button.back"))
                        .callbackData(back).build())).build();
        String prompt = i18n.msg(lang, "bot.feedback.reply");
        Integer id = messageId > 0 ? messenger.editMessage(chatId, messageId, prompt, keyboard)
                : messenger.sendWithKeyboard(chatId, prompt, keyboard);
        if (id == null || id <= 0) {
            messenger.send(chatId, i18n.msg(lang, "bot.feedback.failed"));
            return 0;
        }
        session.rememberPanel(id);
        session.expectBilling(id, action);
        return id;
    }

    boolean promptBilling(long owner, String action, int panel) {
        BotLanguage lang = resolveLanguage(owner);
        String topic = feedback.billingTopic(owner, action);
        if (topic == null) return false;
        resetSession(owner);
        UserSession session = getSession(owner);
        // Keep the original request intact when the admin replies to a ticket.
        if (panel > 0 && !action.startsWith("billing:reply:")) {
            session.rememberPanel(panel);
            showPanel(owner, session, panel, i18n.msg(lang, "bot.ai." + topic), keyboards.targetKeyboard(lang, session));
        }
        int id = messenger.askSensitiveReply(owner, i18n.msg(lang, "bot.ai." + topic) + "\n"
                + i18n.msg(lang, "bot.ai.payment_prompt"));
        if (id > 0) session.expectBilling(id, action);
        else messenger.send(owner, i18n.msg(lang, "bot.feedback.failed"));
        return true;
    }

    boolean handleFeedbackReply(long owner, Integer replyId, String text) {
        UserSession session = getSession(owner);
        if (!session.awaitingFeedback() || (replyId != null && !session.isFeedbackReply(replyId))
                || text.startsWith("/")) {
            return false;
        }
        BotLanguage lang = resolveLanguage(owner);
        String action = session.billingAction();
        if (action != null) {
            if (action.startsWith("billing:reply:") && replyId == null) return false;
            if (text.isBlank() || text.length() > FeedbackRequest.MAX_LENGTH) {
                messenger.send(owner, i18n.msg(lang, action.startsWith("billing:reply:") ? "bot.ai.payment_prompt" : "bot.feedback.reply"));
                return true;
            }
            String status = feedbackStatus(UserSession.GENERAL_SUPPORT.equals(action)
                    ? feedback.submit(owner, text) : feedback.submitBilling(owner, action, text));
            String message = i18n.msg(lang, "bot.feedback." + status);
            int panel = session.panelId();
            if ("sent".equals(status)) resetSession(owner);
            if (panel > 0 && "sent".equals(status)) {
                showPanel(owner, session, 0, message, keyboards.mainMenuKeyboard(lang));
            } else {
                messenger.send(owner, message);
            }
            return true;
        }
        String result = submitFeedback(owner, text);
        resetSession(owner);
        showPanel(owner, session, 0, i18n.msg(lang, "bot.feedback." + result), keyboards.mainMenuKeyboard(lang));
        return true;
    }

    private void handleFeedback(long chatId, long userId, String message) {
        messenger.send(chatId, i18n.msg(resolveLanguage(userId), "bot.feedback." + submitFeedback(userId, message)));
    }

    private String submitFeedback(long userId, String message) {
        if (message.isBlank() || message.length() > FeedbackRequest.MAX_LENGTH) {
            return "usage";
        }
        return feedbackStatus(feedback.submit(userId, message));
    }

    private String feedbackStatus(FeedbackService.Result result) {
        return switch (result) {
            case SENT -> "sent";
            case RATE_LIMITED -> "rate_limited";
            case SEND_FAILED -> "failed";
            case BLOCKED, FORBIDDEN -> "blocked";
        };
    }

    void startExport(long chatId, long userId, int editMessageId, BotWorkAdmission admission) {
        startExport(chatId, userId, editMessageId, admission, null);
    }

    void startExport(long chatId, long userId, int editMessageId, BotWorkAdmission admission,
                     String periodPreset) {
        BotLanguage lang = resolveLanguage(userId);
        UserSession session = getSession(userId);

        String targetIdentifier = session.getChatId();

        if (targetIdentifier == null) {
            session.reset();
            recoverPanel(chatId, session, lang);
            return;
        }

        if (offerPremiumIfLocked(userId, editMessageId, session, session.getFromDate())) return;
        String taskId;
        String cancelButtonText = i18n.msg(lang, "bot.button.cancel_export");
        try {
            if (checkActiveExportAndNotify(chatId, userId, lang)) {
                return;
            }
            taskId = admission.start(() -> periodPreset == null
                    ? jobProducer.enqueue(userId, chatId, targetIdentifier,
                            session.getTopicId(), session.getFromDate(), session.getToDate(), cancelButtonText)
                    : jobProducer.enqueue(userId, chatId, targetIdentifier, session.getTopicId(),
                            session.getFromDate(), session.getToDate(), null, null, cancelButtonText, periodPreset));
            if (taskId == null) {
                return;
            }
        } catch (ExportAccess.PremiumRequired denied) {
            showPremium(userId, editMessageId, session);
            return;
        } catch (ExportJobProducer.WorkerUnavailableException ex) {
            if (notifyMaintenance(userId)) return;
            offerRetry(chatId, editMessageId, session, periodPreset, lang, "bot.error.export_unavailable");
            return;
        } catch (IllegalStateException ex) {
            log.warn("Попытка дублирующего экспорта от пользователя {}: {}", userId, ex.getMessage());
            messenger.send(chatId, i18n.msg(lang, "bot.error.active_export_exists"));
            session.reset();
            return;
        } catch (Exception ex) {
            log.error("Ошибка при постановке задачи в очередь: {}", ex.getMessage(), ex);
            offerRetry(chatId, editMessageId, session, periodPreset, lang, "bot.error.queue_fail");
            return;
        }

        String chatDisplay = session.getChatDisplay();
        String dateInfo = queueDisplayBuilder.dateInfo(lang, session);
        String from = session.getFromDate();
        String to = session.getToDate();
        // Invalidate all submitting buttons before attempting Telegram or Redis status updates.
        session.accepted(taskId);

        String queueInfo = "";
        try {
            queueInfo = queueDisplayBuilder.build(lang, jobProducer.getUserQueuePosition(taskId));
        } catch (org.springframework.dao.DataAccessException ex) {
            // The reservation is already committed. Queue position is optional.
            log.warn("Queue position unavailable for accepted task {}", taskId, ex);
        }

        String resultText = i18n.msg(lang, "bot.task.accepted",
                taskId, chatDisplay, dateInfo, queueInfo);

        InlineKeyboardMarkup cancelKeyboard = InlineKeyboardMarkup.builder()
                .keyboardRow(new InlineKeyboardRow(
                        InlineKeyboardButton.builder()
                                .text(cancelButtonText)
                                .callbackData(ExportBot.CB_CANCEL_EXPORT + ":" + taskId)
                                .build()))
                .build();

        boolean edited = editMessageId > 0 && messenger.tryEditMessageWithOutcome(
                chatId, editMessageId, resultText, cancelKeyboard) == BotMessenger.EditOutcome.UPDATED;
        int sentMsgId = edited ? editMessageId : messenger.sendWithKeyboardGetId(chatId, resultText, cancelKeyboard);
        registerQueueCard(jobProducer, messenger, taskId, chatId, sentMsgId);

        log.info("Пользователь {} запросил экспорт чата {}, taskId={}, from={}, to={}",
                userId, chatDisplay, taskId, from, to);
    }

    static void registerQueueCard(ExportJobProducer jobs, BotMessenger messenger,
                                  String taskId, long chatId, int messageId) {
        if (messageId > 0) {
            if (jobs.storeQueueMsgId(taskId, chatId, messageId)) return;
            try {
                var current = jobs.getQueueMessageRef(taskId);
                if (current != null && current.chatId() == chatId) {
                    // A slow Telegram request may finish after the worker published its own card.
                    if (current.messageId() != messageId) messenger.deleteSensitiveMessage(chatId, messageId);
                    return;
                }
            } catch (RuntimeException ex) {
                log.warn("Could not reconcile queue card for {}", taskId);
            }
        }
        jobs.markQueueMessageRefFinal(taskId, true);
    }

    private void offerRetry(long chatId, int messageId, UserSession session, String preset,
                            BotLanguage lang, String errorKey) {
        session.offerRetry(preset);
        String summary = i18n.msg(lang, errorKey) + "\n\n"
                + i18n.msg(lang, "bot.prompt.from_range_header", session.getChatDisplay())
                + queueDisplayBuilder.dateInfo(lang, session);
        session.rememberPanel(messageId);
        showRangePanel(chatId, session, lang, summary);
    }

    void startQuickRangeExport(long chatId, long userId, int messageId, int days, BotWorkAdmission admission) {
        UserSession session = getSession(userId);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).withNano(0);
        LocalDateTime from = days == 1 ? now.minusHours(24)
                : now.toLocalDate().minusDays(days - 1L).atStartOfDay();
        session.setFromDate(from.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        session.setToDate(now.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        startExport(chatId, userId, messageId, admission, days == 1 ? "24h" : days + "d");
    }

    public boolean checkActiveExportAndNotify(long chatId, long userId, BotLanguage lang) {
        String activeTaskId = jobProducer.getActiveExport(userId);
        if (activeTaskId != null) {
            messenger.sendWithKeyboard(chatId, i18n.msg(lang, "bot.error.active_export_exists_id", activeTaskId),
                    keyboards.activeExportKeyboard(lang, activeTaskId));
            return true;
        }
        return false;
    }

    boolean needsLanguage(long userId) {
        return userUpserter.getLanguage(userId).flatMap(BotLanguage::fromCode).isEmpty();
    }

    void notifyMisplacedKey(long userId) {
        if (needsLanguage(userId)) {
            askLanguage(userId);
            return;
        }
        messenger.sendSensitive(userId, i18n.msg(resolveLanguage(userId), "bot.ai.key_outside"), null);
    }

    void askLanguage(long chatId) {
        messenger.sendWithKeyboard(chatId,
                i18n.msg(BotLanguage.EN, "bot.start.choose_language"),
                keyboards.languageChoiceKeyboard());
    }

    private void handleStart(long chatId, long userId) {
        BotLanguage stored = userUpserter.getLanguage(userId)
                .flatMap(BotLanguage::fromCode)
                .orElse(null);
        if (stored == null) {
            askLanguage(chatId);
            return;
        }
        if (chatId == userId) {
            messenger.setChatCommands(chatId, i18n.commands(stored));
        }
        getSession(userId).rememberPanel(messenger.sendWithKeyboard(chatId,
                i18n.msg(stored, "bot.start.help"),
                keyboards.mainMenuKeyboard(stored)));
    }

    record ExportCancellation(String taskId, ExportJobProducer.CancelRequestResult result) {
    }

    ExportCancellation cancelCurrentExport(long owner) {
        String taskId = jobProducer.currentExportReservation(owner);
        if (taskId == null) {
            return null;
        }
        return cancelExport(owner, taskId);
    }

    ExportCancellation cancelExport(long owner, String taskId) {
        var result = jobProducer.requestCancelIfCurrent(owner, taskId);
        if (result.accepted()) {
            jobProducer.completeCancelRequest(owner, taskId, result, false);
        }
        return new ExportCancellation(taskId, result);
    }

    void cancelPendingSupport(long owner) {
        UserSession session = getSession(owner);
        if (session.awaitingFeedback() && !session.leaveSupportPanel()) resetSession(owner);
    }

    void resetSession(long owner) {
        int prompt = sessionRegistry.resetExisting(owner);
        if (prompt > 0) messenger.deleteSensitiveMessage(owner, prompt);
    }

    void notifyCancellationUnavailable(long owner) {
        messenger.send(owner, i18n.msg(resolveLanguage(owner), "bot.error.internal"));
    }

    boolean notifyMaintenance(long owner) {
        long seconds = jobProducer.maintenanceSeconds();
        if (seconds <= 0) {
            return false;
        }
        String clock = String.format(java.util.Locale.ROOT, "%02d:%02d:%02d",
                seconds / 3600, seconds / 60 % 60, seconds % 60);
        messenger.send(owner, i18n.msg(resolveLanguage(owner), "bot.error.maintenance", clock));
        return true;
    }

    void notifyExportServiceUnavailable(long owner) {
        messenger.send(owner, i18n.msg(resolveLanguage(owner), "bot.error.export_unavailable"));
    }

    void notifyExportCancellation(long owner, ExportCancellation cancellation, boolean silentWhenNoExport) {
        if (cancellation == null && silentWhenNoExport) {
            return;
        }
        if (cancellation == null && needsLanguage(owner)) {
            askLanguage(owner);
            return;
        }
        BotLanguage lang = resolveLanguage(owner);
        if (cancellation == null) {
            messenger.send(owner, i18n.msg(lang, "bot.cancel.no_active"));
            return;
        }
        String taskId = cancellation.taskId();
        var result = cancellation.result();
        messenger.withTaskMessageLock(taskId, () -> {
            boolean cancelled = result.accepted() && jobProducer.isJobCancelled(taskId);
            String text = cancelled ? i18n.msg(lang, "bot.cancel.ok", taskId) : switch (result.status()) {
                case REQUESTED -> i18n.msg(lang, "bot.cancel.requested", taskId);
                case TOO_LATE -> i18n.msg(lang, "bot.cancel.too_late");
                case NOT_ACTIVE -> i18n.msg(lang, "bot.cancel.no_active");
            };
            if (!result.accepted()) {
                messenger.sendGetId(owner, text);
                return;
            }
            var message = jobProducer.getQueueMessageRef(taskId);
            if (message != null && messenger.tryEditMessageWithoutKeyboardWithOutcome(message.chatId(),
                    message.messageId(), text) != BotMessenger.EditOutcome.PERMANENT_FAILURE) return;
            int fallback = messenger.sendGetId(owner, text);
            if (fallback <= 0) return;
            if (message != null && message.chatId() == owner) {
                // Only replace the card Telegram rejected, never a newer card or another chat.
                jobProducer.replaceRejectedQueueMessage(taskId, message, fallback);
            } else if (message == null && jobProducer.isQueueMessageRefFinal(taskId)
                    && jobProducer.getQueueMessageRef(taskId) == null) {
                // An initial send can publish its reference while the fallback is in flight.
                jobProducer.storeQueueMsgId(taskId, owner, fallback);
            }
            if (!cancelled && jobProducer.isJobCancelled(taskId)) {
                messenger.editMessageWithoutKeyboard(owner, fallback, i18n.msg(lang, "bot.cancel.ok", taskId));
            }
        });
    }

    private void handleSettings(long chatId, long userId) {
        BotLanguage lang = resolveLanguage(userId);
        messenger.sendWithKeyboard(chatId,
                i18n.msg(lang, "bot.settings.title"),
                keyboards.settingsKeyboard(lang, userUpserter.preservesLinks(userId)));
    }

    private void handleTextInput(long chatId, long userId, String text, BotWorkAdmission admission) {
        UserSession session = getSession(userId);
        switch (session.getState()) {
            case AWAITING_FROM_DATE -> handleFromDateInput(chatId, userId, text);
            case AWAITING_TO_DATE -> handleToDateInput(chatId, userId, text, admission);
            default -> handleChatIdentifier(chatId, userId, text);
        }
    }

    private void handleChatIdentifier(long chatId, long userId, String input) {
        BotLanguage lang = resolveLanguage(userId);
        if (checkActiveExportAndNotify(chatId, userId, lang)) {
            return;
        }

        var eligibility = chatEligibilityService.check(input);
        if (!eligibility.eligible()) {
            promptTargetCorrection(chatId, getSession(userId), lang, "private_chat_forbidden".equals(eligibility.errorCode())
                    ? "bot.error.private_chat_forbidden" : "bot.error.invalid_format");
            return;
        }

        ChatFullInfo chatInfo = messenger.getChatInfo(eligibility.displayName());
        if (chatInfo != null && !isExportableChat(chatInfo)) {
            promptTargetCorrection(chatId, getSession(userId), lang, "bot.error.private_chat_forbidden");
            return;
        }

        UserSession session = getSession(userId);
        int panel = session.panelId();
        resetSession(userId);
        session.rememberPanel(panel);
        session.setChatId(eligibility.canonicalIdentifier());
        session.setTopicId(eligibility.topicId());
        session.setChatDisplay(ChatEligibilityService.withTopic(
                chatDisplay(chatInfo, eligibility.displayName()), eligibility.topicId()));
        session.setState(UserSession.State.AWAITING_DATE_CHOICE);

        showRangePanel(chatId, session, lang, i18n.msg(lang, "bot.prompt.choose_range", session.getChatDisplay()));
    }

    static boolean isExportableChat(ChatFullInfo chatInfo) {
        if (chatInfo.getType() == null) {
            return false;
        }
        return EXPORTABLE_CHAT_TYPES.contains(chatInfo.getType().toLowerCase(Locale.ROOT));
    }

    private static String chatDisplay(ChatFullInfo chatInfo, String fallback) {
        if (chatInfo == null) {
            return fallback;
        }
        String username = chatInfo.getUserName();
        if (username != null && !username.isBlank()) {
            return "@" + username;
        }
        String title = chatInfo.getTitle();
        if (title != null && !title.isBlank()) {
            return title;
        }
        return fallback;
    }

    private void promptTargetCorrection(long chatId, UserSession session, BotLanguage lang, String key) {
        String text = i18n.msg(lang, key);
        session.setState(UserSession.State.AWAITING_TARGET);
        showPanel(chatId, session, session.panelId(), text, keyboards.targetKeyboard(lang, session));
    }

    boolean offerPremiumIfLocked(long owner, int panel, UserSession session, String from) {
        if (!jobProducer.requiresPremium(owner, from)) return false;
        showPremium(owner, panel, session);
        return true;
    }

    private void showPremium(long owner, int panel, UserSession session) {
        BotLanguage lang = resolveLanguage(owner);
        session.setFromDate(null);
        session.setToDate(null);
        session.setState(UserSession.State.AWAITING_DATE_CHOICE);
        boolean recurring = keyboards.recurringSalesOpen();
        showPanel(owner, session, panel > 0 ? panel : session.panelId(),
                i18n.msg(lang, recurring ? "bot.export.subscription_limit" : "bot.export.limit",
                        ExportAccess.firstFreeDate().format(BotInputParser.dateFormat())),
                keyboards.premiumKeyboard(lang, session, recurring));
    }

    private void showRangePanel(long chatId, UserSession session, BotLanguage lang, String text) {
        showPanel(chatId, session, session.panelId(), text, keyboards.rangeKeyboard(lang, session, jobProducer.historyLocked(chatId)));
    }

    private void showPanel(long chatId, UserSession session, int panel, String text, InlineKeyboardMarkup keyboard) {
        session.rememberPanel(panel > 0 ? messenger.editMessage(chatId, panel, text, keyboard)
                : messenger.sendWithKeyboard(chatId, text, keyboard));
    }

    private String datePrompt(UserSession session, BotLanguage lang) {
        String header = i18n.msg(lang, "bot.prompt.from_range_header", session.getChatDisplay());
        if (session.getState() == UserSession.State.AWAITING_FROM_DATE) {
            return header + i18n.msg(lang, "bot.prompt.from_date");
        }
        return session.getFromDate() != null ? toDatePrompt(lang, session)
                : header + i18n.msg(lang, "bot.prompt.from_start_line") + i18n.msg(lang, "bot.prompt.to_date");
    }

    private void promptDateCorrection(long chatId, UserSession session, BotLanguage lang) {
        showRangePanel(chatId, session, lang, i18n.msg(lang, "bot.error.invalid_date_format")
                + "\n\n" + datePrompt(session, lang));
    }

    void recoverPanel(long chatId, UserSession session, BotLanguage lang) {
        boolean target = session.getState() == UserSession.State.AWAITING_TARGET;
        if (target || session.getState() == UserSession.State.IDLE || session.getChatId() == null) {
            if (!target && session.getState() != UserSession.State.IDLE) session.setState(UserSession.State.IDLE);
            var menu = target ? keyboards.targetKeyboard(lang, session) : keyboards.mainMenuKeyboard(lang);
            String help = i18n.msg(lang, target ? "bot.prompt.target" : "bot.start.help");
            showPanel(chatId, session, session.panelId(), help, menu);
            return;
        }
        String text = switch (session.getState()) {
            case AWAITING_FROM_DATE, AWAITING_TO_DATE -> datePrompt(session, lang);
            default -> i18n.msg(lang, "bot.prompt.choose_range", session.getChatDisplay())
                    + queueDisplayBuilder.dateInfo(lang, session);
        };
        showRangePanel(chatId, session, lang, text);
    }

    private void handleFromDateInput(long chatId, long userId, String text) {
        BotLanguage lang = resolveLanguage(userId);
        LocalDate date = BotInputParser.parseDate(text);
        if (date == null) {
            promptDateCorrection(chatId, getSession(userId), lang);
            return;
        }
        UserSession session = getSession(userId);
        String from = date.atStartOfDay().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        if (offerPremiumIfLocked(userId, session.panelId(), session, from)) return;
        session.setFromDate(from);
        session.setState(UserSession.State.AWAITING_TO_DATE);
        showRangePanel(chatId, session, lang, toDatePrompt(lang, session));
    }

    String toDatePrompt(BotLanguage lang, UserSession session) {
        var date = LocalDateTime.parse(session.getFromDate()).toLocalDate();
        return i18n.msg(lang, "bot.prompt.from_range_header", session.getChatDisplay()) + "\n"
                + i18n.msg(lang, "bot.prompt.from_date_set", date.format(BotInputParser.dateFormat()))
                + " " + i18n.msg(lang, "bot.prompt.to_date_inline").stripLeading();
    }

    void finishDateRange(long chatId, long userId, int messageId, LocalDate date, BotWorkAdmission admission) {
        UserSession session = getSession(userId);
        LocalDate end = date == null ? LocalDate.now(ZoneOffset.UTC) : date;
        if (session.getFromDate() != null && end.isBefore(LocalDateTime.parse(session.getFromDate()).toLocalDate())) {
            BotLanguage lang = resolveLanguage(userId);
            String error = i18n.msg(lang, "bot.error.reversed_dates");
            session.rememberPanel(messageId);
            showRangePanel(chatId, session, lang, error + "\n\n" + datePrompt(session, lang));
            return;
        }
        session.setToDate(date == null ? null : date.atTime(END_OF_DAY).toString());
        startExport(chatId, userId, messageId, admission);
    }

    private void handleToDateInput(long chatId, long userId, String text, BotWorkAdmission admission) {
        BotLanguage lang = resolveLanguage(userId);
        LocalDate date = BotInputParser.parseDate(text);
        if (date == null) {
            promptDateCorrection(chatId, getSession(userId), lang);
            return;
        }
        finishDateRange(chatId, userId, getSession(userId).panelId(), date, admission);
    }

    private BotLanguage resolveLanguage(long userId) {
        return userUpserter.resolveLanguage(userId);
    }

    private UserSession getSession(long userId) {
        return sessionRegistry.get(userId);
    }
}
