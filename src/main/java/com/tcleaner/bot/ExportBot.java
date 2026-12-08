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

import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.commands.BotCommand;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    private static final class PendingUpdates {
        CompletableFuture<Void> tail;
        int count;
    }

    private final ExecutorService updates = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<Long, PendingUpdates> pendingByOwner = new HashMap<>();
    private int pendingUpdates;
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
    private BotSubscriptionCommands subscriptionCommands;
    @Value("${dashboard.auth.admin.telegram-id:0}")
    private long dashboardAdmin;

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
        java.net.URI parsed;
        try {
            parsed = java.net.URI.create(miniAppUrl);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "dashboard.mini-app.url некорректен: " + miniAppUrl
                    + " (не парсится как URI). Установите TRAEFIK_DASHBOARD_DOMAIN.", ex);
        }
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase();
        String host = parsed.getHost() == null ? "" : parsed.getHost().toLowerCase();
        if (!"https".equals(scheme) || host.isEmpty() || BANNED_MINIAPP_HOSTS.contains(host)) {
            throw new IllegalStateException(
                    "dashboard.mini-app.url некорректен: " + miniAppUrl
                    + ". Требуется публичный HTTPS-URL (Telegram Mini App не принимает http/localhost)."
                    + " Установите TRAEFIK_DASHBOARD_DOMAIN в окружении контейнера.");
        }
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
        List<BotCommand> defaultCommands = buildCommands(BotLanguage.EN);
        messenger.setMyCommands(defaultCommands, null);
        for (BotLanguage lang : BotLanguage.allActive()) {
            messenger.setMyCommands(buildCommands(lang), lang.getTelegramApiCode());
        }
        messenger.resetChatMenuButton();
        if (dashboardAdmin > 0) {
            messenger.setAdminChatMenuButton(dashboardAdmin, miniAppUrl);
        }
    }

    private List<BotCommand> buildCommands(BotLanguage lang) {
        return List.of(
                new BotCommand("/start", i18n.msg(lang, "bot.command.start")),
                new BotCommand("/cancel", i18n.msg(lang, "bot.command.cancel")),
                new BotCommand("/settings", i18n.msg(lang, "bot.command.settings")),
                new BotCommand("/subscribe", i18n.msg(lang, "bot.command.subscribe")),
                new BotCommand("/subscriptions", i18n.msg(lang, "bot.command.subscriptions")),
                new BotCommand("/feedback", i18n.msg(lang, "bot.command.feedback"))
        );
    }

    @Override
    public String getBotToken() {
        return botToken;
    }

    @Override
    public LongPollingUpdateConsumer getUpdatesConsumer() {
        return this;
    }

    @Override
    public void consume(List<Update> batch) {
        batch.forEach(this::enqueueUpdate);
    }

    private void enqueueUpdate(Update update) {
        long owner = extractUserId(update);
        if (cancelActiveAnalysis(update, owner)) {
            return;
        }
        PendingUpdates pending;
        CompletableFuture<Void> next;
        synchronized (pendingByOwner) {
            if (updates.isShutdown()) {
                return;
            }
            pending = pendingByOwner.get(owner);
            if (pendingUpdates >= MAX_PENDING_UPDATES
                    || pending != null && pending.count >= MAX_PENDING_PER_OWNER) {
                overloadDrops.increment();
                return;
            }
            if (pending == null) {
                pending = new PendingUpdates();
                pendingByOwner.put(owner, pending);
                next = CompletableFuture.runAsync(() -> consume(update), updates);
            } else {
                next = pending.tail.handleAsync((ignored, failure) -> {
                    consume(update);
                    return null;
                }, updates);
            }
            pending.tail = next;
            pending.count++;
            pendingUpdates++;
        }
        next.whenComplete((ignored, failure) -> finishUpdate(owner));
    }

    private boolean cancelActiveAnalysis(Update update, long owner) {
        if (aiFlow == null || owner <= 0 || !update.hasMessage()) {
            return false;
        }
        Message message = update.getMessage();
        if (!message.hasText() || message.getChat() == null || !"private".equals(message.getChat().getType())
                || !Long.valueOf(owner).equals(message.getChatId())) {
            return false;
        }
        String command = message.getText().strip().split("\\s+", 2)[0];
        return command.matches("/cancel(?:@[a-zA-Z0-9_]+)?") && !securityGate.isBlocked(owner)
                && aiFlow.cancelActiveAnalysis(owner, () -> commandHandler.handleCancel(owner, owner, true));
    }

    private void finishUpdate(long owner) {
        synchronized (pendingByOwner) {
            pendingUpdates--;
            if (--pendingByOwner.get(owner).count == 0) {
                pendingByOwner.remove(owner);
            }
        }
    }

    @jakarta.annotation.PreDestroy
    void shutdownUpdates() {
        synchronized (pendingByOwner) {
            updates.shutdown();
        }
    }

    public void consume(Update update) {
        long userId = extractUserId(update);
        if (userId > 0 && (securityGate.isBlocked(userId) || isRateLimited(update, userId))) {
            return;
        }
        try {
            processUpdate(update);
        } catch (Exception ex) {
            consumeErrorsCounter.increment();
            log.error("Telegram update processing failed");
        }
    }

    private boolean isRateLimited(Update update, long owner) {
        if (aiFlow != null && update.hasCallbackQuery()
                && BotAiFlow.isAiCallback(update.getCallbackQuery().getData())) {
            return securityGate.isAiFlooded(owner);
        }
        if (aiFlow != null && update.hasMessage()) {
            Message message = update.getMessage();
            if (message.hasText() && message.getText().strip().startsWith("/cancel") && aiFlow.canCancel(owner)) {
                return false;
            }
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

    private void processUpdate(Update update) {
        if (update.hasCallbackQuery()) {
            CallbackQuery callback = update.getCallbackQuery();
            if (!isPrivateChatCallback(callback)) {
                messenger.answerCallback(callback.getId());
                return;
            }
            publishBotUserSeen(callback.getFrom());
            if (aiFlow == null || !aiFlow.callback(callback, (Message) callback.getMessage())) {
                callbackHandler.handleCallbackSafe(callback);
            }
            return;
        }

        if (!update.hasMessage()) {
            return;
        }

        Message message = update.getMessage();
        if (!"private".equals(message.getChat().getType())) {
            return;
        }

        publishBotUserSeen(message.getFrom());

        if (message.getFrom() == null) {
            return;
        }
        if (aiFlow != null && message.hasText() && message.getText().strip().startsWith("/cancel")) {
            long owner = message.getFrom().getId();
            if (aiFlow.cancelMessage(owner)) {
                commandHandler.handleCancel(message.getChatId(), owner, true);
                return;
            }
        }
        if (subscriptionCommands != null && subscriptionCommands.handle(message)) {
            return;
        }
        if (aiFlow != null && aiFlow.message(message)) {
            return;
        }
        if (message.hasText()) {
            commandHandler.handleMessageText(
                    message.getChatId(), message.getFrom().getId(), message.getText().trim());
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
        return "private".equals(message.getChat().getType());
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
