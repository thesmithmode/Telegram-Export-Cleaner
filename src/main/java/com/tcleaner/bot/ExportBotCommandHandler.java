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

    public void handleMessageText(long chatId, long userId, String text) {
        if (text.startsWith("/start")) {
            getSession(userId).reset();
            handleStart(chatId, userId);
        } else if (text.startsWith("/cancel")) {
            handleCancel(chatId, userId);
        } else if (text.startsWith("/settings")) {
            handleSettings(chatId, userId);
        } else if (text.matches("(?s)^/feedback(?:\\s.*)?$")) {
            handleFeedback(chatId, userId, text.substring("/feedback".length()).strip());
        } else {
            handleTextInput(chatId, userId, text);
        }
    }

    private void handleFeedback(long chatId, long userId, String message) {
        BotLanguage lang = resolveLanguage(userId);
        if (message.isEmpty() || message.length() > FeedbackRequest.MAX_LENGTH) {
            messenger.send(chatId, i18n.msg(lang, "bot.feedback.usage"));
            return;
        }
        String result = switch (feedback.submit(userId, message)) {
            case SENT -> "sent";
            case RATE_LIMITED -> "rate_limited";
            case SEND_FAILED -> "failed";
            case BLOCKED, FORBIDDEN -> "blocked";
        };
        messenger.send(chatId, i18n.msg(lang, "bot.feedback." + result));
    }

    public void startExport(long chatId, long userId, int editMessageId) {
        BotLanguage lang = resolveLanguage(userId);
        UserSession session = getSession(userId);

        if (checkActiveExportAndNotify(chatId, userId, lang)) {
            return;
        }

        String targetIdentifier = session.getChatId();

        if (targetIdentifier == null) {
            messenger.send(chatId, i18n.msg(lang, "bot.error.session_expired"));
            session.reset();
            return;
        }

        String taskId;
        String cancelButtonText = i18n.msg(lang, "bot.button.cancel_export");
        try {
            taskId = jobProducer.enqueue(userId, chatId, targetIdentifier,
                    session.getTopicId(), session.getFromDate(), session.getToDate(), cancelButtonText);
        } catch (IllegalStateException ex) {
            log.warn("Попытка дублирующего экспорта от пользователя {}: {}", userId, ex.getMessage());
            messenger.send(chatId, i18n.msg(lang, "bot.error.active_export_exists"));
            session.reset();
            return;
        } catch (Exception ex) {
            log.error("Ошибка при постановке задачи в очередь: {}", ex.getMessage(), ex);
            messenger.send(chatId, i18n.msg(lang, "bot.error.queue_fail"));
            session.reset();
            return;
        }

        String chatDisplay = session.getChatDisplay();
        String dateInfo = queueDisplayBuilder.dateInfo(lang, session);

        boolean fromCache = jobProducer.isLikelyCached(targetIdentifier);
        long pendingInQueue = jobProducer.getUserQueueLength();
        boolean hasActiveJob = jobProducer.hasActiveProcessingJob();
        String queueInfo = queueDisplayBuilder.build(lang, fromCache, pendingInQueue, hasActiveJob);

        String resultText = i18n.msg(lang, "bot.task.accepted",
                taskId, chatDisplay, dateInfo, queueInfo);

        InlineKeyboardMarkup cancelKeyboard = InlineKeyboardMarkup.builder()
                .keyboardRow(new InlineKeyboardRow(
                        InlineKeyboardButton.builder()
                                .text(cancelButtonText)
                                .callbackData(ExportBot.CB_CANCEL_EXPORT + ":" + taskId)
                                .build()))
                .build();

        int sentMsgId;
        if (editMessageId > 0) {
            messenger.editMessage(chatId, editMessageId, resultText, cancelKeyboard);
            sentMsgId = editMessageId;
        } else {
            sentMsgId = messenger.sendWithKeyboardGetId(chatId, resultText, cancelKeyboard);
        }
        if (sentMsgId > 0) {
            if (!jobProducer.storeQueueMsgId(taskId, chatId, sentMsgId)) {
                jobProducer.markQueueMessageRefFinal(taskId, true);
            }
        } else {
            jobProducer.markQueueMessageRefFinal(taskId, true);
        }

        log.info("Пользователь {} запросил экспорт чата {}, taskId={}, from={}, to={}",
                userId, chatDisplay, taskId, session.getFromDate(), session.getToDate());

        session.reset();
    }

    public void startQuickRangeExport(long chatId, long userId, int messageId, int days) {
        UserSession session = getSession(userId);
        LocalDate from = LocalDate.now().minusDays(days - 1L);
        session.setFromDate(from.atStartOfDay().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        session.setToDate(null);
        startExport(chatId, userId, messageId);
    }

    public boolean checkActiveExportAndNotify(long chatId, long userId, BotLanguage lang) {
        String activeTaskId = jobProducer.getActiveExport(userId);
        if (activeTaskId != null) {
            messenger.send(chatId,
                    i18n.msg(lang, "bot.error.active_export_exists_id", activeTaskId));
            return true;
        }
        return false;
    }

    private void handleStart(long chatId, long userId) {
        BotLanguage stored = userUpserter.getLanguage(userId)
                .flatMap(BotLanguage::fromCode)
                .orElse(null);
        if (stored == null) {
            messenger.sendWithKeyboard(chatId,
                    i18n.msg(BotLanguage.EN, "bot.start.choose_language"),
                    keyboards.languageChoiceKeyboard());
            return;
        }
        messenger.sendWithKeyboard(chatId,
                i18n.msg(stored, "bot.start.help"),
                keyboards.mainMenuKeyboard(stored));
    }

    private void handleCancel(long chatId, long userId) {
        handleCancel(chatId, userId, false);
    }

    void handleCancel(long chatId, long userId, boolean silentWhenNoExport) {
        BotLanguage lang = resolveLanguage(userId);
        String activeTaskId = jobProducer.getActiveExport(userId);
        if (activeTaskId == null) {
            if (!silentWhenNoExport) {
                messenger.send(chatId, i18n.msg(lang, "bot.cancel.no_active"));
            }
            return;
        }
        ExportJobProducer.QueueMessageRef message = jobProducer.getQueueMessageRef(activeTaskId);
        ExportJobProducer.CancelRequestResult cancelResult =
                jobProducer.requestCancelIfCurrent(userId, activeTaskId);
        int[] fallbackMessageRef = {0};
        boolean[] queueMessageRefStored = {message != null};
        messenger.withTaskMessageLock(activeTaskId, () -> {
            boolean alreadyCancelled = cancelResult.accepted() && jobProducer.isJobCancelled(activeTaskId);
            String responseText = alreadyCancelled
                    ? i18n.msg(lang, "bot.cancel.ok", activeTaskId)
                    : switch (cancelResult.status()) {
                        case REQUESTED -> i18n.msg(lang, "bot.cancel.requested", activeTaskId);
                        case TOO_LATE -> i18n.msg(lang, "bot.cancel.too_late");
                        case NOT_ACTIVE -> i18n.msg(lang, "bot.cancel.no_active");
                    };
            if (message != null) {
                messenger.editMessageWithoutKeyboard(message.chatId(), message.messageId(), responseText);
            } else {
                fallbackMessageRef[0] = messenger.sendGetId(chatId, responseText);
                if (fallbackMessageRef[0] > 0) {
                    queueMessageRefStored[0] = jobProducer.storeQueueMsgId(
                            activeTaskId, chatId, fallbackMessageRef[0]);
                }
            }
        });
        int fallbackMessageId = fallbackMessageRef[0];
        if (!cancelResult.accepted()) {
            return;
        }

        jobProducer.completeCancelRequest(userId, activeTaskId, cancelResult, !queueMessageRefStored[0]);
        if (jobProducer.isJobCancelled(activeTaskId)) {
            String cancelledText = i18n.msg(lang, "bot.cancel.ok", activeTaskId);
            messenger.withTaskMessageLock(activeTaskId, () -> {
                if (message != null) {
                    messenger.editMessageWithoutKeyboard(message.chatId(), message.messageId(), cancelledText);
                } else if (fallbackMessageId > 0) {
                    messenger.editMessageWithoutKeyboard(chatId, fallbackMessageId, cancelledText);
                }
            });
        }
        getSession(userId).reset();
    }

    private void handleSettings(long chatId, long userId) {
        BotLanguage lang = resolveLanguage(userId);
        messenger.sendWithKeyboard(chatId,
                i18n.msg(lang, "bot.settings.title"),
                keyboards.settingsKeyboard(lang));
    }

    private void handleTextInput(long chatId, long userId, String text) {
        UserSession session = getSession(userId);
        switch (session.getState()) {
            case AWAITING_FROM_DATE -> handleFromDateInput(chatId, userId, text);
            case AWAITING_TO_DATE -> handleToDateInput(chatId, userId, text);
            default -> handleChatIdentifier(chatId, userId, text);
        }
    }

    private void handleChatIdentifier(long chatId, long userId, String input) {
        BotLanguage lang = resolveLanguage(userId);
        if (checkActiveExportAndNotify(chatId, userId, lang)) {
            return;
        }

        String identifier = BotInputParser.extractUsername(input);
        Integer topicId = BotInputParser.extractTopicId(input);
        ChatEligibilityService.ChatEligibility eligibility =
                chatEligibilityService.check(input, identifier, topicId);
        if (!eligibility.eligible()) {
            if ("private_chat_forbidden".equals(eligibility.errorCode())) {
                getSession(userId).reset();
                messenger.send(chatId, i18n.msg(lang, "bot.error.private_chat_forbidden"));
            } else {
                messenger.send(chatId, i18n.msg(lang, "bot.error.invalid_format"));
            }
            return;
        }

        ChatFullInfo chatInfo = messenger.getChatInfo(eligibility.displayName());
        if (chatInfo != null && !isExportableChat(chatInfo)) {
            getSession(userId).reset();
            messenger.send(chatId, i18n.msg(lang, "bot.error.private_chat_forbidden"));
            return;
        }

        UserSession session = getSession(userId);
        session.setChatId(eligibility.canonicalIdentifier());
        session.setTopicId(eligibility.topicId());
        session.setChatDisplay(chatDisplay(chatInfo, eligibility.displayName()));
        session.setState(UserSession.State.AWAITING_DATE_CHOICE);

        messenger.sendWithKeyboard(chatId,
                i18n.msg(lang, "bot.prompt.choose_range", session.getChatDisplay()),
                keyboards.dateChoiceKeyboard(lang));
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

    private void handleFromDateInput(long chatId, long userId, String text) {
        BotLanguage lang = resolveLanguage(userId);
        LocalDate date = BotInputParser.parseDate(text);
        if (date == null) {
            messenger.send(chatId, i18n.msg(lang, "bot.error.invalid_date_format"));
            return;
        }
        UserSession session = getSession(userId);
        session.setFromDate(date.atStartOfDay().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        session.setState(UserSession.State.AWAITING_TO_DATE);
        messenger.sendWithKeyboard(chatId,
                i18n.msg(lang, "bot.prompt.from_date_set", date.format(BotInputParser.dateFormat()))
                        + i18n.msg(lang, "bot.prompt.to_date_inline"),
                keyboards.toDateKeyboard(lang));
    }

    private void handleToDateInput(long chatId, long userId, String text) {
        BotLanguage lang = resolveLanguage(userId);
        LocalDate date = BotInputParser.parseDate(text);
        if (date == null) {
            messenger.send(chatId, i18n.msg(lang, "bot.error.invalid_date_format"));
            return;
        }
        getSession(userId).setToDate(date.atTime(END_OF_DAY).toString());
        startExport(chatId, userId, 0);
    }

    private BotLanguage resolveLanguage(long userId) {
        return userUpserter.resolveLanguage(userId);
    }

    private UserSession getSession(long userId) {
        return sessionRegistry.get(userId);
    }
}
