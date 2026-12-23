package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.events.StatsStreamPublisher;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.longpolling.interfaces.LongPollingUpdateConsumer;
import org.telegram.telegrambots.longpolling.starter.SpringLongPollingBot;

import org.telegram.telegrambots.meta.api.methods.updates.GetUpdates;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.commands.BotCommand;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Component
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class ExportBot implements SpringLongPollingBot, LongPollingUpdateConsumer {

    private static final Logger log = LoggerFactory.getLogger(ExportBot.class);

    static final String CB_EXPORT_ALL = "export_all";
    static final String CB_DATE_RANGE = "date_range";
    static final String CB_FROM_START = "from_start";
    static final String CB_TO_TODAY = "to_today";
    static final String CB_LAST_24H = "last_24h";
    static final String CB_LAST_3D = "last_3d";
    static final String CB_LAST_7D = "last_7d";
    static final String CB_LAST_30D = "last_30d";
    static final String CB_BACK_TO_MAIN = "back_main";
    static final String CB_BACK_TO_DATE_CHOICE = "back_date_choice";
    static final String CB_BACK_TO_FROM_DATE = "back_from_date";
    static final String CB_CANCEL_EXPORT = "cancel_export";
    static final String CB_LANG_PREFIX = "lang:";
    static final String CB_SETTINGS_LANGUAGE = "settings:language";
    static final String CB_SETTINGS_OPEN = "settings:open";
    static final String CB_SUB_CONFIRM_PREFIX = "sub_confirm:";

    private static final java.util.Set<String> BANNED_MINIAPP_HOSTS = java.util.Set.of(
            "localhost", "127.0.0.1", "0.0.0.0", "::1", "[::1]"
    );

    private static final int MAX_PENDING_UPDATES = 256;
    private static final int MAX_PENDING_PER_OWNER = 16;

    private static final int MAX_PENDING_CANCEL_DECISIONS = 256;
    // Each deferred cancel behind an ordinary update has a distinct FIFO predecessor.
    private static final int MAX_PENDING_CANCEL_CONTINUATIONS = MAX_PENDING_UPDATES + MAX_PENDING_CANCEL_DECISIONS;
    private static final Pattern COMMAND = Pattern.compile("^(/\\w+)(?:@(\\S+))?(?=\\s|$)");

    private static final class PendingUpdates {
        CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);
        volatile CompletableFuture<CancelDecision> control = CompletableFuture.completedFuture(null);
        long sequence;
        long cancelledThrough;
        int ordinary;
        int confirmations;
        int controls;
        boolean lastWasCancel;

        // An authorization can arrive while a registration waits. Recheck under the same
        // monitor that chooses cancellation targets. The polling thread only publishes the future.
        <T> T start(long position, Supplier<T> register) {
            for (;;) {
                var decision = control;
                decision.join();
                synchronized (this) {
                    if (decision == control) {
                        return position > cancelledThrough ? register.get() : null;
                    }
                }
            }
        }
    }

    private record CancelDecision(BotAiFlow.CancelNotice analysis,
                                  ExportBotCommandHandler.ExportCancellation export,
                                  boolean exportUnavailable) {
    }

    private final ExecutorService updates = Executors.newVirtualThreadPerTaskExecutor();
    private final ThreadPoolExecutor cancelNotices = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), new ThreadPoolExecutor.DiscardPolicy());
    private final Map<Long, PendingUpdates> pendingByOwner = new HashMap<>();
    private int pendingUpdates;
    private int pendingCancelDecisions;
    private int pendingCancelContinuations;
    private final ThreadPoolExecutor discardedCallbackAcks = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8),
            new ThreadPoolExecutor.DiscardPolicy());
    private volatile boolean stopping;
    private final PollingAcknowledgements pollingAcknowledgements = new PollingAcknowledgements();
    private final Counter overloadDrops;
    private final String botToken;
    private final String miniAppUrl;
    private final BotMessenger messenger;
    private final BotI18n i18n;
    private final ObjectProvider<StatsStreamPublisher> statsPublisherProvider;
    private final Counter consumeErrorsCounter;
    private final BotSecurityGate securityGate;
    private final ExportBotCommandHandler commandHandler;
    private final ExportBotCallbackHandler callbackHandler;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BotAiFlow aiFlow;
    @org.springframework.beans.factory.annotation.Autowired
    private SupportDialog supportDialog;
    @org.springframework.beans.factory.annotation.Autowired
    private BotStars stars;
    @org.springframework.beans.factory.annotation.Autowired
    private BotSubscriptionCommands subscriptionCommands;
    @Value("${dashboard.auth.admin.telegram-id:0}")
    private long dashboardAdmin;
    @Value("${telegram.bot.username}")
    private String botUsername;

    public ExportBot(
            @Value("${telegram.bot.token}") String botToken,
            @Value("${dashboard.mini-app.url}") String miniAppUrl,
            BotMessenger messenger,
            BotI18n i18n,
            ObjectProvider<StatsStreamPublisher> statsPublisherProvider,
            MeterRegistry meterRegistry,
            BotSecurityGate securityGate,
            ExportBotCommandHandler commandHandler,
            ExportBotCallbackHandler callbackHandler
    ) {
        this.botToken = botToken;
        this.miniAppUrl = miniAppUrl;
        this.messenger = messenger;
        this.i18n = i18n;
        this.statsPublisherProvider = statsPublisherProvider;
        this.consumeErrorsCounter = Counter.builder("bot.consume.errors").register(meterRegistry);
        this.overloadDrops = Counter.builder("bot.consume.overload.dropped").register(meterRegistry);
        this.securityGate = securityGate;
        this.commandHandler = commandHandler;
        this.callbackHandler = callbackHandler;
        log.info("Telegram-бот инициализирован");
    }

    @EventListener(ApplicationReadyEvent.class)
    void registerBotCommands() {
        List<BotCommand> defaultCommands = i18n.commands(BotLanguage.EN);
        messenger.setMyCommands(defaultCommands, null);
        for (BotLanguage lang : BotLanguage.allActive()) {
            messenger.setMyCommands(i18n.commands(lang), lang.getTelegramApiCode());
        }
        messenger.resetChatMenuButton();
        if (dashboardAdmin > 0 && isValidMiniAppUrl(miniAppUrl)) {
            messenger.setAdminChatMenuButton(dashboardAdmin, miniAppUrl);
        } else if (dashboardAdmin > 0) {
            log.warn("Skipping admin menu button: dashboard.mini-app.url must be a public HTTPS URL");
        }
    }

    private static boolean isValidMiniAppUrl(String url) {
        try {
            var uri = java.net.URI.create(url);
            String host = uri.getHost();
            return "https".equalsIgnoreCase(uri.getScheme()) && host != null
                    && !BANNED_MINIAPP_HOSTS.contains(host.toLowerCase(java.util.Locale.ROOT))
                    && uri.getUserInfo() == null;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    @Override
    public String getBotToken() {
        return botToken;
    }

    @Override
    public LongPollingUpdateConsumer getUpdatesConsumer() {
        return this;
    }

    // TelegramBots filters previously received update IDs even when our offset has
    // not advanced. Retain failed receipt writes and deferred recap confirmations
    // until the next poll. The unacknowledged Telegram window bounds this map to 100 updates.
    private final java.util.Map<Integer, Update> retryWrites = new java.util.LinkedHashMap<>();

    @Override
    public synchronized void consume(List<Update> batch) {
        if (stopping) return;
        pollingAcknowledgements.register(batch);
        for (Update update : batch) {
            admitUpdate(update);
        }
    }

    private void admitUpdate(Update update) {
        try {
            boolean confirmation = isAnalysisConfirmation(update) || isScheduleConfirmation(update);
            var completion = stars != null && stars.handle(update)
                    ? CompletableFuture.<Void>completedFuture(null) : enqueueUpdate(update, confirmation);
            if (completion == null) {
                retryWrites.put(update.getUpdateId(), update);
                return;
            }
            retryWrites.remove(update.getUpdateId());
            // A recap or schedule confirmation is acknowledged only after the handler has had a chance to persist it.
            // Other slow UI callbacks must not keep Telegram pinned to the first polling page.
            Integer id = update.getUpdateId();
            if (confirmation) completion.whenComplete((unused, failure) -> pollingAcknowledgements.finished(id));
            else pollingAcknowledgements.finished(id);
        } catch (RuntimeException unavailable) {
            recordConsumeError();
            retryWrites.put(update.getUpdateId(), update);
        }
    }

    void bindPollingCursor(java.util.concurrent.atomic.AtomicInteger cursor) {
        pollingAcknowledgements.bindTransportCursor(cursor);
    }

    synchronized GetUpdates nextUpdatesRequest(Integer receivedWatermark) {
        if (!stopping) {
            for (var pending : List.copyOf(retryWrites.values())) admitUpdate(pending);
        }
        return pollingAcknowledgements.nextRequest(receivedWatermark);
    }

    // Null leaves a saturated confirmation in the polling window for readmission.
    private CompletableFuture<Void> enqueueUpdate(Update update, boolean deferOnOverload) {
        long owner = extractUserId(update);
        if (owner <= 0) {
            return CompletableFuture.completedFuture(null);
        }
        boolean cancel = isCancel(update) && !containsPrivateCredential(update, owner);
        if (cancel && !isOwnersPrivateChat(update.getMessage(), owner)) {
            return CompletableFuture.completedFuture(null);
        }
        synchronized (pendingByOwner) {
            if (stopping) {
                return CompletableFuture.completedFuture(null);
            }
            PendingUpdates pending = pendingByOwner.get(owner);
            if (cancel && pending != null && pending.lastWasCancel) {
                return pending.tail;
            }
            if (cancel ? pendingCancelDecisions >= MAX_PENDING_CANCEL_DECISIONS
                            || pendingCancelContinuations >= MAX_PENDING_CANCEL_CONTINUATIONS
                    : pendingUpdates >= MAX_PENDING_UPDATES
                            || pending != null && pending.ordinary >= MAX_PENDING_PER_OWNER) {
                if (deferOnOverload) return null;
                overloadDrops.increment();
                if (containsPrivateCredential(update, owner)) {
                    int messageId = update.getMessage().getMessageId();
                    discardedCallbackAcks.execute(() -> messenger.deleteSensitiveMessage(owner, messageId));
                }
                if (update.hasCallbackQuery()) {
                    String callbackId = update.getCallbackQuery().getId();
                    discardedCallbackAcks.execute(() -> messenger.answerCallback(callbackId));
                }
                return CompletableFuture.completedFuture(null);
            }
            if (pending == null) {
                pending = new PendingUpdates();
                pendingByOwner.put(owner, pending);
            }
            long position = ++pending.sequence;
            pending.lastWasCancel = cancel;
            if (cancel) {
                return enqueueCancel(owner, pending, position);
            }

            boolean confirmation = isAnalysisConfirmation(update);
            pendingUpdates++;
            pending.ordinary++;
            if (confirmation) {
                pending.confirmations++;
            }
            PendingUpdates queue = pending;
            BotWorkAdmission admission = new BotWorkAdmission() {
                @Override
                public <T> T start(Supplier<T> register) {
                    return queue.start(position, register);
                }
            };
            var next = queue.tail.handleAsync((ignored, failure) -> {
                processOrdinaryUpdate(update, owner, admission);
                return (Void) null;
            }, updates);
            queue.tail = next;
            next.whenComplete((ignored, failure) -> finishUpdate(owner, position, false, confirmation));
            return next;
        }
    }

    private CompletableFuture<Void> enqueueCancel(long owner, PendingUpdates pending, long position) {
        pendingCancelDecisions++;
        pendingCancelContinuations++;
        pending.controls++;
        boolean hasConfirmation = pending.confirmations > 0;
        var decision = pending.control.handleAsync((ignored, failure) -> {
            try {
                CancelDecision result = decideCancellation(owner, pending, position, hasConfirmation);
                if (result != null && result.analysis() != null) {
                    cancelNotices.execute(() -> notifyCancellation(owner, result, false));
                }
                return result;
            } catch (Exception ex) {
                recordConsumeError();
                return null;
            } finally {
                synchronized (pendingByOwner) {
                    pendingCancelDecisions--;
                }
            }
        }, updates);
        pending.control = decision;
        // Decide early, but clear the dialog at the command's place in the owner's FIFO.
        var next = pending.tail.handle((ignored, failure) -> null)
                .thenAcceptBothAsync(decision, (ignored, result) -> {
                    if (result != null) {
                        finishCancellation(owner, result);
                    }
                }, updates);
        pending.tail = next;
        next.whenComplete((ignored, failure) -> finishUpdate(owner, position, true, false));
        return next;
    }

    private CancelDecision decideCancellation(long owner, PendingUpdates pending, long position,
                                               boolean hasConfirmation) {
        if (securityGate.isBlocked(owner)) {
            maybeNotifyBlacklistOutage(owner);
            return null;
        }
        if (commandHandler.notifyMaintenance(owner)) return null;
        if (!hasConfirmation && (aiFlow == null || !aiFlow.canCancel(owner))
                && securityGate.isFlooded(owner)) {
            return null;
        }
        synchronized (pending) {
            pending.cancelledThrough = position;
            var analysis = aiFlow == null ? null : aiFlow.stopAnalysis(owner);
            if (aiFlow != null) {
                aiFlow.invalidateCurrentFlow(owner);
            }
            try {
                return new CancelDecision(analysis, commandHandler.cancelCurrentExport(owner), false);
            } catch (Exception ex) {
                recordConsumeError();
                return new CancelDecision(analysis, null, true);
            }
        }
    }

    private void finishCancellation(long owner, CancelDecision decision) {
        boolean cleared = aiFlow != null && aiFlow.clearCancelledFlow(owner);
        if (decision.export() != null && decision.export().result().accepted()) {
            commandHandler.resetSession(owner);
        }
        if (decision.analysis() == null) {
            cancelNotices.execute(() -> notifyCancellation(owner, decision, cleared));
        }
    }

    private void notifyCancellation(long owner, CancelDecision decision, boolean cleared) {
        try {
            if (aiFlow != null) {
                aiFlow.notifyCancellation(owner, decision.analysis(), cleared);
            }
        } finally {
            if (decision.exportUnavailable()) {
                commandHandler.notifyCancellationUnavailable(owner);
            } else {
                commandHandler.notifyExportCancellation(owner, decision.export(), cleared || decision.analysis() != null);
            }
        }
    }

    private static boolean containsPrivateCredential(Update update, long owner) {
        var message = update.getMessage();
        return message != null && isOwnersPrivateChat(message, owner)
                && (com.tcleaner.ai.AiProviders.recognizableKey(message.getText())
                    || com.tcleaner.ai.AiProviders.recognizableKey(message.getCaption()));
    }

    private void deleteRejectedCredential(Update update, long owner) {
        if (containsPrivateCredential(update, owner)) {
            messenger.deleteSensitiveMessage(owner, update.getMessage().getMessageId());
        }
    }

    private boolean isCancel(Update update) {
        if (!update.hasMessage() || !update.getMessage().hasText()) {
            return false;
        }
        var command = COMMAND.matcher(update.getMessage().getText().strip());
        return command.find() && "/cancel".equals(command.group(1)) && addressedToUs(command.group(2));
    }

    private boolean addressedToUs(String recipient) {
        return recipient == null || recipient.equalsIgnoreCase(botUsername);
    }

    private static boolean isOwnersPrivateChat(Message message, long owner) {
        return owner > 0 && message.getChat() != null && "private".equals(message.getChat().getType())
                && Long.valueOf(owner).equals(message.getChatId());
    }

    private static boolean isScheduleConfirmation(Update update) {
        var callback = update.getCallbackQuery();
        return isPrivateChatCallback(callback) && callback.getData() != null
                && callback.getData().startsWith(CB_SUB_CONFIRM_PREFIX);
    }

    private static boolean isAnalysisConfirmation(Update update) {
        if (update.hasCallbackQuery()) {
            String data = update.getCallbackQuery().getData();
            return isPrivateChatCallback(update.getCallbackQuery()) && data != null && (data.startsWith("ai:summary:") || data.startsWith("ai:charge:") || data.startsWith("ai:resume:")
                    || data.startsWith("ai:retry:") || data.startsWith("ai:redeliver:") || data.startsWith("ai:smaller:"));
        }
        long owner = extractUserId(update);
        return update.hasMessage() && update.getMessage().hasText()
                && isOwnersPrivateChat(update.getMessage(), owner)
                && update.getMessage().getReplyToMessage() != null
                && !update.getMessage().getText().startsWith("/")
                && !containsPrivateCredential(update, owner);
    }

    private void finishUpdate(long owner, long position, boolean cancel, boolean confirmation) {
        synchronized (pendingByOwner) {
            var pending = pendingByOwner.get(owner);
            if (cancel) {
                pendingCancelContinuations--;
                pending.controls--;
                if (position == pending.sequence) {
                    pending.lastWasCancel = false;
                }
            } else {
                pendingUpdates--;
                pending.ordinary--;
                if (confirmation) {
                    pending.confirmations--;
                }
            }
            if (pending.ordinary == 0 && pending.controls == 0) {
                pendingByOwner.remove(owner);
            }
            shutdownIfIdle();
        }
    }

    @jakarta.annotation.PreDestroy
    void drainOnShutdown() {
        shutdownUpdates();
        try {
            if (!updates.awaitTermination(15, TimeUnit.SECONDS)
                    || !cancelNotices.awaitTermination(2, TimeUnit.SECONDS)) {
                log.warn("Timed out draining admitted Telegram updates");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    void shutdownUpdates() {
        synchronized (pendingByOwner) {
            stopping = true;
            discardedCallbackAcks.shutdown();
            shutdownIfIdle();
        }
    }

    private void shutdownIfIdle() {
        if (stopping && pendingByOwner.isEmpty()) {
            updates.shutdown();
            cancelNotices.shutdown();
        }
    }

    void consume(Update update) {
        enqueueUpdate(update, false).join();
    }

    private void processOrdinaryUpdate(Update update, long userId, BotWorkAdmission admission) {
        try {
            // enqueueUpdate admits work only for a valid owner.
            boolean blocked = securityGate.isBlocked(userId);
            if (blocked || isRateLimited(update, userId)) {
                deleteRejectedCredential(update, userId);
                if (blocked && ((update.hasMessage() && isOwnersPrivateChat(update.getMessage(), userId))
                        || (update.hasCallbackQuery() && isPrivateChatCallback(update.getCallbackQuery())))) {
                    maybeNotifyBlacklistOutage(userId);
                }
                if (update.hasCallbackQuery()) {
                    messenger.answerCallback(update.getCallbackQuery().getId());
                }
                return;
            }
            // Confirmations only update SQLite. Keep the 48-hour deadline actionable during FloodWait.
            if (isScheduleConfirmation(update)) {
                callbackHandler.handleCallbackSafe(update.getCallbackQuery(), admission);
                return;
            }
            if (supportDialog != null) {
                var callback = update.getCallbackQuery();
                if (callback != null && isPrivateChatCallback(callback)
                        && supportDialog.action(userId, callback.getMessage().getMessageId(), callback.getData())) {
                    messenger.answerCallback(callback.getId());
                    return;
                }
                if (update.hasMessage() && isOwnersPrivateChat(update.getMessage(), userId)
                        && !containsPrivateCredential(update, userId)
                        && supportDialog.reply(userId, update.getMessage())) return;
            }
            if (((update.hasMessage() && isOwnersPrivateChat(update.getMessage(), userId))
                    || (update.hasCallbackQuery() && isPrivateChatCallback(update.getCallbackQuery())))
                    && commandHandler.notifyMaintenance(userId)) {
                deleteRejectedCredential(update, userId);
                if (update.hasCallbackQuery()) {
                    messenger.answerCallback(update.getCallbackQuery().getId());
                }
                return;
            }
            processUpdate(update, admission);
        } catch (Exception ex) {
            recordConsumeError();
        }
    }

    private void maybeNotifyBlacklistOutage(long owner) {
        if (securityGate.claimBlacklistUnavailableNotice()) {
            cancelNotices.execute(() -> commandHandler.notifyExportServiceUnavailable(owner));
        }
    }

    private void recordConsumeError() {
        consumeErrorsCounter.increment();
        log.error("Telegram update processing failed");
    }

    private boolean isRateLimited(Update update, long owner) {
        if (isScheduleConfirmation(update)) {
            return securityGate.isConfirmationFlooded(owner, update.getCallbackQuery().getMessage().getMessageId());
        }
        if (update.hasCallbackQuery()
                && BotSubscriptionCommands.isSubscriptionCallback(update.getCallbackQuery().getData())) {
            return securityGate.isSubscriptionFlooded(owner);
        }
        if (aiFlow != null && update.hasCallbackQuery()
                && BotAiFlow.isAiCallback(update.getCallbackQuery().getData())) {
            return securityGate.isAiFlooded(owner);
        }
        if (aiFlow != null && update.hasMessage()) {
            Message message = update.getMessage();
            if (aiFlow.isInteractive(owner) && BotInputParser.extractUsername(message.getText()) == null) {
                return securityGate.isAiFlooded(owner);
            }
        }
        return securityGate.isFlooded(owner);
    }

    private static long extractUserId(Update update) {
        if (update.hasCallbackQuery() && update.getCallbackQuery().getFrom() != null) {
            return update.getCallbackQuery().getFrom().getId();
        }
        if (update.hasMessage() && update.getMessage().getFrom() != null) {
            return update.getMessage().getFrom().getId();
        }
        return 0L;
    }

    private void processUpdate(Update update, BotWorkAdmission admission) {
        if (update.hasCallbackQuery()) {
            CallbackQuery callback = update.getCallbackQuery();
            if (!isPrivateChatCallback(callback)) {
                messenger.answerCallback(callback.getId());
                return;
            }
            publishBotUserSeen(callback.getFrom());
            String action = callback.getData();
            long owner = callback.getFrom().getId();
            commandHandler.cancelPendingSupport(owner);
            if (stars != null && action != null && (CB_SETTINGS_OPEN.equals(action)
                    || BotKeyboards.SETTINGS_BACK.equals(action) || BotKeyboards.FEEDBACK.equals(action)
                    || action.startsWith(CB_BACK_TO_MAIN) || action.startsWith(CB_BACK_TO_DATE_CHOICE))
                    && callback.getMessage().getMessageId() != null) {
                stars.resetNavigation(owner, callback.getMessage().getMessageId());
            }
            if (action != null && action.startsWith(CB_LANG_PREFIX)) {
                callbackHandler.handleCallbackSafe(callback, admission);
                return;
            }
            if (commandHandler.needsLanguage(owner)) {
                messenger.answerCallback(callback.getId());
                commandHandler.askLanguage(owner);
                return;
            }
            if (action != null && action.startsWith("billing:")) {
                messenger.answerCallback(callback.getId());
                int panel = callback.getMessage() instanceof Message card && card.hasText()
                        && card.getMessageId() != null ? card.getMessageId() : 0;
                if ("billing:back".equals(action)) {
                    messenger.deleteSensitiveMessage(owner, callback.getMessage().getMessageId());
                } else if ("billing:support".equals(action) || "billing:help".equals(action)
                        || "billing:refund".equals(action)) {
                    String back = BotKeyboards.SETTINGS_BACK;
                    if (stars != null && panel > 0) {
                        stars.visit(owner, panel, "billing:support");
                        back = stars.backAction(owner, panel, BotKeyboards.SETTINGS_BACK);
                    }
                    if (aiFlow != null) aiFlow.clearCancelledFlow(owner);
                    int replacement = commandHandler.promptSupport(owner, owner, panel, back);
                    if (stars != null && replacement != panel) stars.copyNavigation(owner, panel, replacement);
                } else if ("billing:terms".equals(action)) {
                    if (stars != null) {
                        if (panel > 0) stars.support(owner, "/terms", panel);
                        else stars.support(owner, "/terms");
                    }
                } else if (commandHandler.promptBilling(owner, action, panel) && aiFlow != null) {
                    aiFlow.clearCancelledFlow(owner);
                }
                return;
            }
            if (subscriptionCommands != null && subscriptionCommands.handleCallback(callback)) {
                if (BotSubscriptionCommands.OPEN.equals(callback.getData())) {
                    leaveInputDialogs(callback.getFrom().getId());
                }
                return;
            }
            if (aiFlow != null && aiFlow.callback(callback, (Message) callback.getMessage(), admission)) {
                if ("ai:keys".equals(action) || "ai:add".equals(action)
                        || action.startsWith("ai:offer:") || action.startsWith("ai:export:")) {
                    commandHandler.resetSession(owner);
                }
                return;
            }
            if (aiFlow != null && (BotKeyboards.NEW_EXPORT.equals(action) || CB_SETTINGS_OPEN.equals(action)
                    || BotKeyboards.SETTINGS_BACK.equals(action) || BotKeyboards.FEEDBACK.equals(action))) {
                // Explicit navigation closes an input prompt, never an already submitted analysis.
                aiFlow.clearCancelledFlow(owner);
            }
            callbackHandler.handleCallbackSafe(callback, admission);
            return;
        }

        if (!update.hasMessage()) {
            return;
        }

        Message message = update.getMessage();
        if (message.getFrom() == null || !isOwnersPrivateChat(message, message.getFrom().getId())) {
            return;
        }
        publishBotUserSeen(message.getFrom());
        // Never forward pasted secrets in command arguments (including feedback)
        // or media captions. Plain text in the key setup dialog is handled below.
        long sender = message.getFrom().getId();
        if (containsPrivateCredential(update, sender)
                && (aiFlow == null || message.getCaption() != null || message.getText().stripLeading().startsWith("/"))) {
            messenger.deleteSensitiveMessage(sender, message.getMessageId());
            commandHandler.notifyMisplacedKey(sender);
            return;
        }
        // Route only the addressed command. Strip the recipient once for every dialog,
        // keeping arguments (including @handles inside them) untouched.
        if (message.hasText()) {
            String input = message.getText().strip();
            var command = COMMAND.matcher(input);
            if (command.find() && command.group(2) != null) {
                if (!addressedToUs(command.group(2))) {
                    return;
                }
                message.setText(command.group(1) + input.substring(command.end()));
            }
        }
        if (message.hasText() && message.getText().stripLeading().startsWith("/")) {
            commandHandler.cancelPendingSupport(sender);
        }
        if ("/paysupport".equals(message.getText())) {
            if (aiFlow != null) aiFlow.clearCancelledFlow(sender);
            commandHandler.promptSupport(sender, sender, 0, BotKeyboards.SETTINGS_BACK);
            return;
        }
        if (stars != null && stars.support(message.getFrom().getId(), message.getText())) return;
        if (commandHandler.needsLanguage(message.getFrom().getId())) {
            // A pasted credential still needs protection on the very first update.
            if (com.tcleaner.ai.AiProviders.recognizableKey(message.getText())) {
                messenger.deleteSensitiveMessage(message.getChatId(), message.getMessageId());
            }
            commandHandler.askLanguage(message.getChatId());
            return;
        }
        if (aiFlow != null && aiFlow.message(message, admission)) {
            return;
        }
        if (message.hasText()
                && commandHandler.handleFeedbackReply(message.getFrom().getId(),
                        message.getReplyToMessage() == null ? null : message.getReplyToMessage().getMessageId(),
                        message.getText().strip())) {
            return;
        }
        if (subscriptionCommands != null && subscriptionCommands.handle(message)) {
            leaveInputDialogs(message.getFrom().getId());
            return;
        }
        if (message.hasText()) {
            commandHandler.handleMessageText(
                    message.getChatId(), message.getFrom().getId(), message.getText().trim(), admission, message.getMessageId());
        }
    }

    private void leaveInputDialogs(long owner) {
        commandHandler.resetSession(owner);
        if (aiFlow != null) {
            aiFlow.clearCancelledFlow(owner);
        }
    }

    /** Same private-chat gate as messages: ignore button clicks outside private chats. */
    private static boolean isPrivateChatCallback(CallbackQuery callback) {
        if (callback == null || callback.getMessage() == null) {
            return false;
        }
        Object maybe = callback.getMessage();
        if (!(maybe instanceof Message message) || message.getChat() == null) {
            return false;
        }
        return callback.getFrom() != null && isOwnersPrivateChat(message, callback.getFrom().getId());
    }

    private void publishBotUserSeen(User from) {
        StatsStreamPublisher publisher = statsPublisherProvider.getIfAvailable();
        if (publisher == null || from == null) {
            return;
        }
        try {
            publisher.publish(StatsEventPayload.builder()
                    .type(StatsEventType.BOT_USER_SEEN)
                    .botUserId(from.getId())
                    .username(from.getUserName())
                    .displayName(QueueDisplayBuilder.displayName(from))
                    .ts(Instant.now())
                    .build());
        } catch (Exception ex) {
            log.warn("bot_user.seen не опубликовано (stats analytics loss): {}", ex.getMessage());
        }
    }
}
