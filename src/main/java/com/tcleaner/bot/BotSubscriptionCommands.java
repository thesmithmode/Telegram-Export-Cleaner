package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.service.subscription.ScheduleAllowance;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

@Component
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
class BotSubscriptionCommands {
    static final String OPEN = "subs:open";

    private static final Logger log = LoggerFactory.getLogger(BotSubscriptionCommands.class);
    private static final String PREFIX = "subs:";
    private static final String TEXT = "bot.subui.";
    private static final List<Integer> PERIODS = List.of(24, 48, 72, 168);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final Duration EXPIRATION = Duration.ofHours(2);
    private static final AtomicLong SCREEN_TOKENS = new AtomicLong(ThreadLocalRandom.current().nextLong(1L << 52));

    private final SubscriptionService subscriptions;
    private final ChatUpserter chats;
    private final ChatRepository chatRepository;
    private final BotUserUpserter users;
    private final ChatEligibilityService eligibility;
    private final BotMessenger messenger;
    private final BotI18n i18n;
    private final BotKeyboards keyboards;
    private final Map<Long, Flow> flows = new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired
    private BotSessionRegistry sessions;

    @org.springframework.beans.factory.annotation.Autowired
    private ScheduledRecaps recaps;
    @org.springframework.beans.factory.annotation.Autowired
    private AiVault vault;
    @org.springframework.beans.factory.annotation.Autowired
    private AiProviders providers;

    private enum Screen {
        EMPTY, LIST, CHANNEL, BAD_CHANNEL, PERIOD, HOUR, TENS, MINUTE, LINKS, REVIEW,
        ACTIVE, PAUSED, ARCHIVE, ARCHIVED, REVIEW_SCHEDULE, EDIT_LINKS, RECAP, PROMPT, CONNECTION, REVIEW_RECAP, DELETE
    }

    private static final class Flow {
        private final long owner;
        private final long chatId;
        private int messageId;
        private int replyId;
        private Screen afterChannel = Screen.PERIOD;
        private Screen screen;
        private Instant updatedAt = Instant.now();
        private long generation;
        private Set<String> actions = Set.of();
        private Long chatRef;
        private int listPage;
        private int archivePage;
        private long archiveVersion;
        private long activeCount;
        private int listSize;
        private ScheduleAllowance scheduleAllowance;
        private String channel;
        private Long subscriptionId;
        private int periodIndex;
        private int hour;
        private int minute;
        private int minuteStart;
        private Boolean links;
        private boolean recap;
        private boolean custom;
        private String instruction;
        private String draftInstruction;
        private String keyId;
        private String recapRevision;

        private Flow(long owner, long chatId, int messageId) {
            this.owner = owner;
            this.chatId = chatId;
            this.messageId = messageId;
        }
    }

    private record Choice(String label, String action) { }

    BotSubscriptionCommands(SubscriptionService subscriptions, ChatUpserter chats, ChatRepository chatRepository,
                            BotUserUpserter users, ChatEligibilityService eligibility, BotMessenger messenger,
                            BotI18n i18n, BotKeyboards keyboards) {
        this.subscriptions = subscriptions;
        this.chats = chats;
        this.chatRepository = chatRepository;
        this.users = users;
        this.eligibility = eligibility;
        this.messenger = messenger;
        this.i18n = i18n;
        this.keyboards = keyboards;
    }

    boolean handle(Message message) {
        if (!message.hasText() || message.getFrom() == null) {
            return false;
        }
        User user = message.getFrom();
        String input = message.getText().strip();
        String[] parts = input.split("\\s+");
        String command = parts[0];
        Flow flow = flows.get(user.getId());
        boolean channelReply = !input.startsWith("/") && flow != null && flow.chatId == message.getChatId()
                && flow.replyId > 0 && message.getReplyToMessage() != null
                && message.getReplyToMessage().getMessageId() == flow.replyId
                && !expired(flow);
        if (!channelReply && !"/subscribe".equals(command) && !"/subscriptions".equals(command)) {
            return false;
        }
        BotLanguage lang = users.resolveLanguage(user.getId());
        try {
            if (channelReply) {
                Integer answer = message.getMessageId();
                boolean prompt = flow.screen == Screen.PROMPT;
                boolean removed = answer != null && answer > 0 && answer != flow.messageId
                        && (prompt || BotInputParser.standaloneTarget(input))
                        && messenger.deleteSensitiveMessage(flow.chatId, answer);
                if (!removed) {
                    clearPrompt(flow);
                    flow.messageId = 0;
                }
                if (!prompt) {
                    selectChannel(flow, user, lang, input);
                } else if (input.isBlank() || input.length() > 2000 || AiProviders.recognizableKey(input)) {
                    show(flow, lang, Screen.PROMPT, null);
                } else {
                    flow.draftInstruction = input;
                    show(flow, lang, Screen.CONNECTION, null);
                }
            } else {
                Flow next = new Flow(user.getId(), message.getChatId(), 0);
                replaceFlow(next);
                if ("/subscribe".equals(command)) {
                    begin(next, lang, user, parts);
                } else if (parts.length == 1) {
                    showList(next, lang);
                } else {
                    handleLegacyAction(next, lang, parts);
                }
            }
        } catch (RuntimeException ex) {
            reportError(message.getChatId(), user.getId(), lang, ex);
        }
        return true;
    }

    static boolean isSubscriptionCallback(String data) {
        return data != null && data.startsWith(PREFIX);
    }

    boolean handleCallback(CallbackQuery callback) {
        String data = callback.getData();
        if (!isSubscriptionCallback(data)) {
            return false;
        }
        messenger.answerCallback(callback.getId());
        if (!(callback.getMessage() instanceof Message message) || callback.getFrom() == null) {
            return true;
        }
        User user = callback.getFrom();
        long owner = user.getId();
        long chatId = message.getChatId();
        BotLanguage lang = users.resolveLanguage(owner);
        if (owner != chatId) {
            messenger.send(chatId, i18n.msg(lang, TEXT + "stale"));
            return true;
        }
        try {
            if (OPEN.equals(data)) {
                Flow next = new Flow(owner, chatId, message.getMessageId());
                replaceFlow(next);
                showList(next, lang);
                return true;
            }
            Flow flow = flows.get(owner);
            String prefix = flow == null ? "" : PREFIX + flow.generation + ":";
            if (flow == null || expired(flow) || flow.messageId != message.getMessageId()
                    || !data.startsWith(prefix) || !flow.actions.contains(data.substring(prefix.length()))) {
                // A second tap can reach us after this same card has already
                // advanced. The new keyboard is still valid. Leave it intact.
                if (flow != null && flow.messageId == message.getMessageId() && !expired(flow)) return true;
                if (sessions != null && sessions.get(owner).panelId() == message.getMessageId()) return true;
                if (flow != null && expired(flow) && flows.remove(owner, flow)) clearPrompt(flow);
                var reopen = InlineKeyboardButton.builder().text(i18n.msg(lang, TEXT + "open"))
                        .callbackData(OPEN).build();
                messenger.editMessage(chatId, message.getMessageId(), i18n.msg(lang, TEXT + "stale"),
                        InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(reopen)).build());
                return true;
            }
            transition(flow, data.substring(prefix.length()), user, lang);
        } catch (RuntimeException ex) {
            reportError(chatId, owner, lang, ex);
        }
        return true;
    }

    private void replaceFlow(Flow next) {
        Flow old = flows.put(next.owner, next);
        if (old != null) clearPrompt(old);
    }

    private void clearPrompt(Flow flow) {
        int prompt = flow.replyId;
        flow.replyId = 0;
        // A failed ForceReply can fall back to the navigation card itself.
        if (prompt > 0 && prompt != flow.messageId) messenger.deleteSensitiveMessage(flow.chatId, prompt);
    }

    @Scheduled(fixedDelay = 600_000L)
    void evictExpiredFlows() {
        flows.entrySet().removeIf(entry -> expired(entry.getValue()));
    }

    private static boolean expired(Flow flow) {
        return flow.updatedAt.plus(EXPIRATION).isBefore(Instant.now());
    }

    long generationForTest(long owner) {
        return flows.get(owner).generation;
    }

    private void begin(Flow flow, BotLanguage lang, User user, String[] parts) {
        var visible = visibleSubscriptions(flow.owner);
        if (!subscriptions.scheduleAllowance(flow.owner).canAdd(activeCount(visible))) {
            showList(flow, lang);
            return;
        }
        if (parts.length == 1) {
            show(flow, lang, Screen.CHANNEL, null);
            return;
        }
        if (parts.length != 4) {
            throw new IllegalArgumentException("Invalid subscription command");
        }
        setSchedule(flow, Integer.parseInt(parts[2]), parts[3]);
        flow.afterChannel = Screen.LINKS;
        selectChannel(flow, user, lang, parts[1]);
    }

    private void selectChannel(Flow flow, User user, BotLanguage lang, String input) {
        var target = eligibility.check(input);
        if (!target.eligible()) {
            show(flow, lang, Screen.BAD_CHANNEL, null);
            return;
        }
        ChatFullInfo info = messenger.getChatInfo(target.displayName());
        if (info != null && !ExportBotCommandHandler.isExportableChat(info)) {
            show(flow, lang, Screen.BAD_CHANNEL, null);
            return;
        }
        Instant now = Instant.now();
        users.upsert(flow.owner, user.getUserName(), QueueDisplayBuilder.displayName(user), now);
        Chat chat = chats.upsert(target.canonicalIdentifier(), target.displayName(), target.topicId(),
                info == null ? null : info.getTitle(), now);
        flow.chatRef = chat.getId();
        flow.channel = ChatEligibilityService.withTopic(target.displayName(), target.topicId());
        show(flow, lang, flow.afterChannel, null);
    }

    private void transition(Flow flow, String action, User user, BotLanguage lang) {
        String[] parts = action.split(":", 2);
        switch (parts[0]) {
            case "menu" -> {
                flows.remove(flow.owner, flow);
                clearPrompt(flow);
                Integer panel = messenger.editMessage(flow.chatId, flow.messageId, i18n.msg(lang, "bot.start.help"),
                        keyboards.mainMenuKeyboard(lang));
                if (sessions != null) {
                    var session = sessions.get(flow.owner);
                    session.reset();
                    session.rememberPanel(panel);
                }
            }
            case "new" -> {
                Flow next = new Flow(flow.owner, flow.chatId, flow.messageId);
                replaceFlow(next);
                begin(next, lang, user, new String[]{"/subscribe"});
            }
            case "cancel" -> {
                if (flow.subscriptionId == null) {
                    showList(flow, lang);
                } else {
                    showCard(flow, lang, owned(flow));
                }
            }
            case "back" -> back(flow, parts[1], lang);
            case "page" -> {
                flow.listPage = Integer.parseInt(parts[1]);
                showList(flow, lang);
            }
            case "archive" -> showArchive(flow, lang);
            case "archive_page" -> {
                flow.archivePage = Integer.parseInt(parts[1]);
                showArchive(flow, lang);
            }
            case "archive_show" -> {
                flow.subscriptionId = Long.parseLong(parts[1]);
                var archived = subscriptions.findOwned(flow.owner, flow.subscriptionId)
                        .filter(row -> row.getStatus() == SubscriptionStatus.ARCHIVED).orElseThrow();
                flow.archiveVersion = archived.getVersion();
                showCard(flow, lang, archived);
            }
            case "restore" -> showCard(flow, lang,
                    subscriptions.restore(flow.subscriptionId, flow.owner, flow.archiveVersion));
            case "show" -> {
                flow.subscriptionId = Long.parseLong(parts[1]);
                showCard(flow, lang, owned(flow));
            }
            case "period" -> {
                flow.periodIndex = Integer.parseInt(parts[1]);
                show(flow, lang, Screen.HOUR, null);
            }
            case "hour" -> {
                flow.hour = Integer.parseInt(parts[1]);
                show(flow, lang, Screen.TENS, null);
            }
            case "minute_start" -> {
                flow.minuteStart = Integer.parseInt(parts[1]);
                show(flow, lang, Screen.MINUTE, null);
            }
            case "minute" -> {
                flow.minute = flow.minuteStart + Integer.parseInt(parts[1]);
                show(flow, lang, flow.subscriptionId == null ? Screen.LINKS : Screen.REVIEW_SCHEDULE, null);
            }
            case "links" -> {
                flow.links = "on".equals(parts[1]);
                show(flow, lang, Screen.REVIEW, null);
            }
            case "create" -> {
                var created = flow.recap
                        ? recaps.create(flow.owner, flow.chatRef, PERIODS.get(flow.periodIndex), time(flow),
                                flow.links, null, flow.keyId, flow.instruction)
                        : subscriptions.createReviewed(flow.owner, flow.chatRef, PERIODS.get(flow.periodIndex),
                                time(flow), flow.links, null);
                showCard(flow, lang, created);
            }
            case "recap" -> show(flow, lang, Screen.RECAP, null);
            case "brief" -> {
                flow.draftInstruction = null;
                show(flow, lang, Screen.CONNECTION, null);
            }
            case "prompt" -> show(flow, lang, Screen.PROMPT, null);
            case "key" -> {
                flow.instruction = flow.draftInstruction;
                flow.keyId = "default".equals(parts[1]) ? null : parts[1];
                flow.recap = true;
                show(flow, lang, flow.subscriptionId == null ? Screen.REVIEW : Screen.REVIEW_RECAP, null);
            }
            case "save_recap" -> showCard(flow, lang, recaps.save(flow.owner, owned(flow).getId(),
                    flow.recapRevision, flow.keyId, flow.instruction));
            case "no_recap" -> {
                if (flow.subscriptionId == null) {
                    flow.recap = false;
                    flow.draftInstruction = flow.instruction = flow.keyId = null;
                    show(flow, lang, Screen.REVIEW, null);
                } else {
                    var current = owned(flow);
                    recaps.disable(flow.owner, current.getId(), flow.recapRevision);
                    showCard(flow, lang, current);
                }
            }
            case "pause" -> changeStatus(flow, lang, SubscriptionStatus.ACTIVE);
            case "resume" -> changeStatus(flow, lang, SubscriptionStatus.PAUSED);
            case "delete" -> {
                if (parts.length == 2) {
                    subscriptions.delete(owned(flow).getId());
                    showList(flow, lang);
                } else {
                    show(flow, lang, Screen.DELETE, owned(flow));
                }
            }
            case "edit_schedule" -> {
                var subscription = owned(flow);
                setSchedule(flow, subscription.getPeriodHours(), subscription.getDesiredTimeMsk());
                show(flow, lang, Screen.PERIOD, null);
            }
            case "save_schedule" -> showCard(flow, lang, subscriptions.updateSchedule(flow.owner,
                    owned(flow).getId(), PERIODS.get(flow.periodIndex), time(flow)));
            case "edit_links" -> {
                var subscription = owned(flow);
                if (parts.length == 2) {
                    showCard(flow, lang, subscriptions.updateLinks(flow.owner, subscription.getId(), "on".equals(parts[1])));
                } else {
                    show(flow, lang, Screen.EDIT_LINKS, subscription);
                }
            }
            default -> throw new IllegalArgumentException("Unknown subscription action");
        }
    }

    private void back(Flow flow, String target, BotLanguage lang) {
        switch (target) {
            case "list" -> showList(flow, lang);
            case "archive" -> showArchive(flow, lang);
            case "card" -> showCard(flow, lang, owned(flow));
            default -> show(flow, lang, Screen.valueOf(target.toUpperCase(Locale.ROOT)), null);
        }
    }

    private void changeStatus(Flow flow, BotLanguage lang, SubscriptionStatus expected) {
        var current = owned(flow);
        if (current.getStatus() != expected) {
            showCard(flow, lang, current);
            return;
        }
        showCard(flow, lang, expected == SubscriptionStatus.ACTIVE
                ? subscriptions.pause(current.getId()) : subscriptions.resume(current.getId()));
    }

    private void handleLegacyAction(Flow flow, BotLanguage lang, String[] parts) {
        String action = parts[1];
        if (parts.length != ("edit".equals(action) ? 5 : 3)) {
            throw new IllegalArgumentException("Invalid subscription command");
        }
        flow.subscriptionId = Long.parseLong(parts[2]);
        var subscription = owned(flow);
        switch (action) {
            case "show" -> showCard(flow, lang, subscription);
            case "pause" -> changeStatus(flow, lang, SubscriptionStatus.ACTIVE);
            case "resume" -> changeStatus(flow, lang, SubscriptionStatus.PAUSED);
            case "delete" -> show(flow, lang, Screen.DELETE, subscription);
            case "edit" -> {
                setSchedule(flow, Integer.parseInt(parts[3]), parts[4]);
                show(flow, lang, Screen.REVIEW_SCHEDULE, null);
            }
            default -> throw new IllegalArgumentException("Unknown subscription command");
        }
    }

    private static void setSchedule(Flow flow, int period, String time) {
        int index = PERIODS.indexOf(period);
        if (index < 0 || !time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw new IllegalArgumentException("Unsupported subscription schedule");
        }
        LocalTime parsed = LocalTime.parse(time, CLOCK);
        flow.periodIndex = index;
        flow.hour = parsed.getHour();
        flow.minute = parsed.getMinute();
        flow.minuteStart = flow.minute / 10 * 10;
    }

    private ChatSubscription owned(Flow flow) {
        return subscriptions.findOwned(flow.owner, flow.subscriptionId)
                .filter(row -> row.getStatus() != SubscriptionStatus.ARCHIVED).orElseThrow();
    }

    private List<ChatSubscription> visibleSubscriptions(long owner) {
        return subscriptions.listForUser(owner).stream()
                .filter(row -> row.getStatus() != SubscriptionStatus.ARCHIVED).toList();
    }

    private static long activeCount(List<ChatSubscription> rows) {
        return rows.stream().filter(row -> row.getStatus() == SubscriptionStatus.ACTIVE).count();
    }

    private void showList(Flow flow, BotLanguage lang) {
        var visible = visibleSubscriptions(flow.owner);
        flow.activeCount = activeCount(visible);
        flow.listSize = visible.size();
        flow.scheduleAllowance = subscriptions.scheduleAllowance(flow.owner);
        flow.listPage = Math.max(0, Math.min(flow.listPage, Math.max(0, (visible.size() - 1) / 10)));
        int start = flow.listPage * 10;
        flow.subscriptionId = null;
        show(flow, lang, visible.isEmpty() ? Screen.EMPTY : Screen.LIST, null,
                visible.subList(start, Math.min(start + 10, visible.size())));
    }

    private void showArchive(Flow flow, BotLanguage lang) {
        var archived = subscriptions.listForUser(flow.owner).stream()
                .filter(row -> row.getStatus() == SubscriptionStatus.ARCHIVED).toList();
        flow.listSize = archived.size();
        flow.archivePage = Math.max(0, Math.min(flow.archivePage, Math.max(0, (archived.size() - 1) / 10)));
        int start = flow.archivePage * 10;
        flow.subscriptionId = null;
        show(flow, lang, Screen.ARCHIVE, null, archived.subList(start, Math.min(start + 10, archived.size())));
    }

    private void showCard(Flow flow, BotLanguage lang, ChatSubscription subscription) {
        flow.subscriptionId = subscription.getId();
        flow.draftInstruction = flow.instruction = flow.keyId = flow.recapRevision = null;
        flow.recap = false;
        if (recaps != null) recaps.settings(flow.owner, subscription.getId()).ifPresent(settings -> {
            flow.recap = true;
            flow.recapRevision = settings.revision();
            flow.keyId = settings.keyId();
            flow.custom = settings.custom();
        });
        show(flow, lang, subscription.getStatus() == SubscriptionStatus.ARCHIVED ? Screen.ARCHIVED
                : subscription.getStatus() == SubscriptionStatus.PAUSED ? Screen.PAUSED : Screen.ACTIVE,
                subscription);
    }

    private String chatName(Flow flow, ChatSubscription subscription) {
        if (subscription.getChatRefId().equals(flow.chatRef) && flow.channel != null) {
            return flow.channel;
        }
        return chatRepository.findById(subscription.getChatRefId())
                .map(chat -> ChatEligibilityService.storedDisplayName(
                        chat.getCanonicalChatId(), chat.getChatIdRaw(), chat.getTopicId()))
                .orElse(String.valueOf(subscription.getChatRefId()));
    }

    private static String time(Flow flow) {
        return LocalTime.of(flow.hour, flow.minute).format(CLOCK);
    }

    private String linkValue(BotLanguage lang, boolean enabled) {
        return i18n.msg(lang, TEXT + (enabled ? "links_on_value" : "links_off_value"));
    }

    private void show(Flow flow, BotLanguage lang, Screen screen, ChatSubscription subscription) {
        show(flow, lang, screen, subscription, List.of());
    }

    private void show(Flow flow, BotLanguage lang, Screen screen, ChatSubscription subscription,
                      List<ChatSubscription> listedSubscriptions) {
        flow.screen = screen;
        flow.updatedAt = Instant.now();
        flow.generation = SCREEN_TOKENS.incrementAndGet();
        clearPrompt(flow);
        var rows = choices(flow, lang, listedSubscriptions);
        var markup = InlineKeyboardMarkup.builder();
        var actions = new HashSet<String>();
        for (var row : rows) {
            var buttons = new InlineKeyboardRow();
            for (var choice : row) {
                buttons.add(InlineKeyboardButton.builder().text(choice.label())
                        .callbackData("plans".equals(choice.action()) ? "ai:plans"
                                : PREFIX + flow.generation + ":" + choice.action()).build());
                actions.add(choice.action());
            }
            markup.keyboardRow(buttons);
        }
        flow.actions = Set.copyOf(actions);
        String text = screenText(flow, lang, subscription);
        var keyboard = markup.build();
        if (flow.messageId == 0 || !messenger.tryEditMessage(flow.chatId, flow.messageId, text, keyboard)) {
            flow.messageId = messenger.sendWithKeyboardGetId(flow.chatId, text, keyboard);
        }
        if (screen == Screen.CHANNEL || screen == Screen.BAD_CHANNEL || screen == Screen.PROMPT) {
            String prompt = screen == Screen.PROMPT ? i18n.msg(lang, "bot.ai.instruction_invalid")
                    : i18n.msg(lang, TEXT + "reply_channel");
            flow.replyId = messenger.askSensitiveReply(flow.chatId, prompt);
            if (flow.replyId <= 0 && flow.messageId > 0) {
                // Keep the addressable card even if Telegram also refuses the hint edit.
                // Ordinary messages must remain available for manual exports.
                flow.replyId = flow.messageId;
                messenger.tryEditMessage(flow.chatId, flow.messageId, text + "\n\n" + prompt, keyboard);
            }
        }
    }

    private boolean aiEnabled() {
        return vault != null && vault.enabled();
    }

    private Map<String, String> connections(long owner) {
        var labels = new java.util.LinkedHashMap<String, String>();
        var profiles = vault.profiles(owner);
        for (var c : vault.connections(owner)) {
            String provider = c.credential().provider();
            if (!AiProviders.supportsRecap(provider)) continue;
            profiles.stream().filter(p -> p.credential().equals(c.credential())).findFirst().ifPresent(p ->
                    labels.put(c.id(), BotAiFlow.keyLabel(c, providers.get(provider).label()) + " · " + p.displayName()));
        }
        return labels;
    }

    private String recapText(Flow flow, BotLanguage lang, boolean review) {
        if (!flow.recap) return "";
        String connection = flow.keyId == null ? i18n.msg(lang, TEXT + "default_key")
                : connections(flow.owner).getOrDefault(flow.keyId, i18n.msg(lang, "bot.ai.reconfigure"));
        if (flow.keyId == null) {
            var active = vault.activeProfile(flow.owner);
            if (active.isPresent()) {
                var current = active.get();
                String name = providers.get(current.credential().provider()).label();
                connection += " (" + name + " · " + current.displayName() + ")";
            } else {
                connection += " (" + i18n.msg(lang, vault.hasPersonalDefault(flow.owner)
                        ? "bot.ai.reconfigure" : "bot.ai.service") + ")";
            }
        }
        boolean custom = review ? flow.instruction != null : flow.custom;
        String mode = i18n.msg(lang, custom ? TEXT + "custom" : "bot.ai.summary");
        String detail = review && custom ? "\n" + flow.instruction : "";
        return "\n\n" + mode + " · " + connection + detail
                + (review ? "\n\n" + i18n.msg(lang, TEXT + "consent") : "");
    }

    private String screenText(Flow flow, BotLanguage lang, ChatSubscription subscription) {
        String key = TEXT + flow.screen.name().toLowerCase(Locale.ROOT);
        return switch (flow.screen) {
            case MINUTE -> i18n.msg(lang, key, String.format(Locale.ROOT, "%02d", flow.hour));
            case ACTIVE, PAUSED, ARCHIVED -> i18n.msg(lang, key, chatName(flow, subscription),
                    i18n.msg(lang, TEXT + "period." + PERIODS.indexOf(subscription.getPeriodHours())),
                    subscription.getDesiredTimeMsk(), linkValue(lang, subscription.isPreserveLinks()))
                    + recapText(flow, lang, false);
            case ARCHIVE -> i18n.msg(lang, TEXT + (flow.listSize == 0 ? "archive_empty" : "archive"));
            case REVIEW_RECAP -> i18n.msg(lang, TEXT + "recap") + recapText(flow, lang, true);
            case REVIEW -> i18n.msg(lang, key, flow.channel, i18n.msg(lang, TEXT + "period." + flow.periodIndex),
                    time(flow), linkValue(lang, flow.links), "") + recapText(flow, lang, true);
            case EMPTY, LIST -> i18n.msg(lang, key) + "\n" + (flow.scheduleAllowance.unlimited()
                    ? i18n.msg(lang, TEXT + "usage_unlimited", flow.activeCount)
                    : i18n.msg(lang, TEXT + "usage", flow.activeCount, flow.scheduleAllowance.limit().orElseThrow()))
                    + (!flow.scheduleAllowance.canAdd(flow.activeCount) ? "\n" + i18n.msg(lang, TEXT + "limit") : "");
            case REVIEW_SCHEDULE -> i18n.msg(lang, key, i18n.msg(lang, TEXT + "period." + flow.periodIndex), time(flow));
            case DELETE -> i18n.msg(lang, key, chatName(flow, subscription));
            case EDIT_LINKS -> i18n.msg(lang, key, linkValue(lang, subscription.isPreserveLinks()));
            default -> i18n.msg(lang, key);
        };
    }

    private List<List<Choice>> choices(Flow flow, BotLanguage lang, List<ChatSubscription> listedSubscriptions) {
        List<List<Choice>> rows = new ArrayList<>();
        switch (flow.screen) {
            case EMPTY -> addListActions(rows, flow, lang);
            case LIST -> {
                for (var subscription : listedSubscriptions) {
                    String prefix = subscription.getStatus() == SubscriptionStatus.PAUSED ? "⏸ " : "🟢 ";
                    rows.add(List.of(new Choice(prefix + chatName(flow, subscription), "show:" + subscription.getId())));
                }
                var navigation = new ArrayList<Choice>();
                if (flow.listPage > 0) navigation.add(button(lang, "previous", "page:" + (flow.listPage - 1)));
                if (flow.listSize > (flow.listPage + 1) * 10) {
                    navigation.add(button(lang, "next", "page:" + (flow.listPage + 1)));
                }
                if (!navigation.isEmpty()) rows.add(navigation);
                addListActions(rows, flow, lang);
            }
            case ARCHIVE -> {
                for (var subscription : listedSubscriptions) {
                    rows.add(List.of(new Choice("📦 " + chatName(flow, subscription) + " · " + subscription.getDesiredTimeMsk(),
                            "archive_show:" + subscription.getId())));
                }
                var navigation = new ArrayList<Choice>();
                if (flow.archivePage > 0) navigation.add(button(lang, "previous", "archive_page:" + (flow.archivePage - 1)));
                if (flow.listSize > (flow.archivePage + 1) * 10) {
                    navigation.add(button(lang, "next", "archive_page:" + (flow.archivePage + 1)));
                }
                if (!navigation.isEmpty()) rows.add(navigation);
            }
            case ARCHIVED -> rows.add(List.of(button(lang, "resume", "restore")));
            case PERIOD -> addGrid(rows, 4, 2, i -> button(lang, "period." + i, "period:" + i));
            case HOUR -> addGrid(rows, 24, 4, i -> new Choice(String.format(Locale.ROOT, "%02d:00", i), "hour:" + i));
            case TENS -> addGrid(rows, 6, 3,
                    i -> new Choice(String.format(Locale.ROOT, "%02d–%02d", i * 10, i * 10 + 9), "minute_start:" + (i * 10)));
            case MINUTE -> addGrid(rows, 10, 5,
                    i -> new Choice(String.format(Locale.ROOT, "%02d:%02d", flow.hour, flow.minuteStart + i), "minute:" + i));
            case LINKS -> rows.add(linkChoices(lang, "links"));
            case REVIEW -> {
                rows.add(List.of(button(lang, "create", "create")));
                if (aiEnabled()) rows.add(List.of(button(lang, "recap", "recap")));
            }
            case RECAP -> {
                if (aiEnabled()) {
                    rows.add(List.of(new Choice(i18n.msg(lang, "bot.ai.summary"), "brief"), button(lang, "custom", "prompt")));
                }
                if (flow.subscriptionId == null ? flow.recap : flow.recapRevision != null) {
                    rows.add(List.of(button(lang, "file_only", "no_recap")));
                }
            }
            case PROMPT -> { }
            case CONNECTION -> {
                rows.add(List.of(button(lang, "default_key", "key:default")));
                connections(flow.owner).forEach((id, title) -> rows.add(List.of(new Choice(BotAiFlow.telegramButtonLabel(title), "key:" + id))));
            }
            case REVIEW_RECAP -> rows.add(List.of(button(lang, "save_schedule", "save_recap")));
            case REVIEW_SCHEDULE -> rows.add(List.of(button(lang, "save_schedule", "save_schedule")));
            case EDIT_LINKS -> rows.add(linkChoices(lang, "edit_links"));
            case ACTIVE, PAUSED -> {
                rows.add(List.of(button(lang, "edit_schedule", "edit_schedule")));
                rows.add(List.of(button(lang, "edit_links_button", "edit_links")));
                if (aiEnabled() || flow.recap) rows.add(List.of(button(lang, "recap", "recap")));
                String status = flow.screen == Screen.ACTIVE ? "pause" : "resume";
                rows.add(List.of(button(lang, status, status), button(lang, "delete_button", "delete")));
            }
            case DELETE -> rows.add(List.of(button(lang, "delete_yes", "delete:yes")));
            case CHANNEL, BAD_CHANNEL -> { }
        }
        switch (flow.screen) {
            case EMPTY, LIST -> { }
            case ACTIVE, PAUSED, ARCHIVE -> rows.add(List.of(button(lang, "back", "back:list")));
            case ARCHIVED -> rows.add(List.of(button(lang, "back", "back:archive")));
            case RECAP -> rows.add(List.of(button(lang, "back", flow.subscriptionId == null ? "back:review" : "back:card")));
            case PROMPT, CONNECTION -> rows.add(List.of(button(lang, "back", "back:recap")));
            case REVIEW_RECAP -> rows.add(List.of(button(lang, "back", "back:connection"), button(lang, "cancel", "cancel")));
            case CHANNEL, BAD_CHANNEL -> rows.add(List.of(button(lang, "back", "back:list")));
            case EDIT_LINKS -> rows.add(List.of(button(lang, "back", "back:card")));
            case DELETE -> rows.add(List.of(button(lang, "cancel", "cancel")));
            default -> rows.add(List.of(button(lang, "back", "back:" + previous(flow)), button(lang, "cancel", "cancel")));
        }
        rows.add(List.of(new Choice(i18n.msg(lang, "bot.button.main_menu"), "menu")));
        return rows;
    }

    private static String previous(Flow flow) {
        return switch (flow.screen) {
            case PERIOD -> flow.subscriptionId == null ? "channel" : "card";
            case HOUR -> "period";
            case TENS -> "hour";
            case MINUTE -> "tens";
            case LINKS, REVIEW_SCHEDULE -> "minute";
            case REVIEW -> "links";
            default -> throw new IllegalStateException("No previous subscription screen");
        };
    }

    private void addListActions(List<List<Choice>> rows, Flow flow, BotLanguage lang) {
        rows.add(List.of(button(lang, "archive_button", "archive")));
        if (flow.scheduleAllowance.canAdd(flow.activeCount)) rows.add(List.of(button(lang, "new", "new")));
        else if (flow.scheduleAllowance.limit().orElseThrow() < 100 && keyboards.canShowPlans()) rows.add(List.of(button(lang, "plans", "plans")));
    }

    private Choice button(BotLanguage lang, String key, String action) {
        return new Choice(i18n.msg(lang, TEXT + key), action);
    }

    private List<Choice> linkChoices(BotLanguage lang, String action) {
        return List.of(button(lang, "links_on", action + ":on"), button(lang, "links_off", action + ":off"));
    }

    private static void addGrid(List<List<Choice>> rows, int count, int width, IntFunction<Choice> choice) {
        for (int first = 0; first < count; first += width) {
            List<Choice> row = new ArrayList<>(width);
            for (int index = first; index < Math.min(first + width, count); index++) {
                row.add(choice.apply(index));
            }
            rows.add(row);
        }
    }

    private void reportError(long chatId, long owner, BotLanguage lang, RuntimeException error) {
        String key = TEXT + "conflict";
        if (error instanceof SubscriptionService.ScheduleLimitReached) {
            key = TEXT + "limit";
        } else if (error instanceof NoSuchElementException) {
            key = "bot.subscription.not_found";
        } else if (error instanceof IllegalArgumentException || error instanceof DateTimeParseException) {
            key = "bot.subscription.manage_usage";
        } else if (!(error instanceof OptimisticLockingFailureException)) {
            log.warn("Subscription action failed for user {}", owner, error);
        }
        messenger.send(chatId, i18n.msg(lang, key));
    }
}
