package com.tcleaner.bot;

import com.tcleaner.ai.AiAnalysis;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiValidationAdmission;
import com.tcleaner.ai.AiVault;
import com.tcleaner.ai.AiShorterExportService;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class BotAiFlow implements ScheduledRecapGenerator {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BotAiFlow.class);
    private static final Duration TTL = Duration.ofMinutes(10);
    private static final Duration ANALYSIS_TIMEOUT = Duration.ofMinutes(2);
    private static final String PREFIX = "ai:";
    private static final String ID_PATTERN = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private enum Step {
        KEY, VERIFY, CATALOG_RETRY, PROBE, LOADING, PROVIDER, MODEL, RECAP_CHOICE, INSTRUCTION,
        RECAP_PROFILE, RECAP_MODEL, EFFORT, SEARCH, REMOVE, RENAME
    }

    private static final class Flow {
        String nonce = UUID.randomUUID().toString();
        final String bindingId = nonce;
        final Instant expiry;
        Step step;
        RecapPasses.Pass access;
        String exportId;
        String provider;
        AiProviders.Model model;
        AiProviders.Model candidate;
        AiVault.Credential credential;
        byte[] pendingKey;
        List<AiProviders.Model> availableModels;
        String modelQuery = "";
        boolean freeOnly;
        int modelPage;
        String currentModel;
        String instruction;
        String recoveryId;
        String unsent;
        boolean newQuestion;
        boolean question;
        boolean bonus;
        int ceiling;
        RecapQuota.Entry queued;
        String checkpoint;
        Flow setupParent;
        ResultCard recapParent;
        AiVault.Credential failedKey;
        Step choiceParent;
        boolean acceptsInstruction;
        List<AiVault.Profile> choices;
        int screenId;
        int replyPromptId;
        String expectedRevision;
        int probeRevision;
        String probeAction;
        ScheduledRecaps.Dispatch schedule;
        boolean extendedProbe;
        volatile SnapshotDownload download;
        volatile boolean cancelled;

        Flow(Step step, Instant now) {
            this.step = step;
            this.expiry = now.plus(TTL);
        }

        boolean expired(Instant now) {
            return !expiry.isAfter(now);
        }
    }

    private final class SnapshotDownload extends FutureTask<Void> {
        private final String offerId;

        SnapshotDownload(String offerId, Runnable download) {
            super(download, null);
            this.offerId = offerId;
        }

        @Override
        public void run() {
            try {
                super.run();
            } finally {
                // A cancelled FutureTask can be done while its I/O is still running.
                snapshotDownloads.remove(offerId, this);
            }
        }

        void cancelDownload() {
            cancel(true);
            if (requests.remove(this)) {
                snapshotDownloads.remove(offerId, this);
            }
        }
    }

    private enum RecapStage {
        QUEUED(false), PREPARING(false), PROVIDER(false), DELIVERING(false),
        DONE(true), FAILED(true), CANCELLED(true);
        final boolean terminal;
        RecapStage(boolean terminal) { this.terminal = terminal; }
    }

    record ResultCard(String text, List<InlineKeyboardRow> rows) { }

    private static final class Job {
        final AtomicBoolean cancelled = new AtomicBoolean();
        final String id = UUID.randomUUID().toString();
        final Instant deadline;
        final String redeliveryId;
        String scheduledExport;
        boolean silent;
        String scheduledFailure;
        RecapQuota.Entry entry;
        volatile OwnerAlerts.Fault failure;
        volatile boolean deliveryExpired;
        volatile boolean started;
        FutureTask<Void> task;
        volatile ScheduledFuture<?> timeout;
        final AtomicReference<RecapStage> stage = new AtomicReference<>(RecapStage.QUEUED);
        boolean updatePending;
        boolean terminalRetryScheduled;
        boolean terminalFallbackSent;
        String terminalRetryStatus;
        final Object statusLock = new Object();
        boolean sendingLastPart;
        volatile int statusMessageId;
        volatile String lastStatus;
        volatile ResultCard result;
        int terminalRetries;

        Job(Instant deadline, String redeliveryId) {
            this.deadline = deadline;
            this.redeliveryId = redeliveryId;
        }
    }

    private static final class AnalysisDeadlineExceeded extends RuntimeException { }
    private static final class ScheduledTokensExhausted extends RuntimeException { }

    private static final class OwnerLock extends ReentrantLock {
        int users;
    }

    private final Map<Long, OwnerLock> ownerLocks = new ConcurrentHashMap<>();
    private final Map<Long, Flow> flows = new ConcurrentHashMap<>();
    private final Map<Long, Job> jobs = new ConcurrentHashMap<>();
    private final Map<String, SnapshotDownload> snapshotDownloads = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8));
    // Slow BYOK requests and file downloads must not occupy paid service slots.
    private final ThreadPoolExecutor managedRequests = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2));
    private final ThreadPoolExecutor keyChecks = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8));
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1);
    private final ThreadPoolExecutor recapNotices = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16));
    private final ThreadPoolExecutor notices = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), new ThreadPoolExecutor.DiscardPolicy());
    @Autowired private ScheduledResultStore scheduledResults;
    @Autowired private OwnerAlerts ownerAlerts;
    @Autowired private ScheduledRecaps schedules;
    private final ThreadPoolExecutor scheduledDownloads = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(100));
    @Autowired private RecapQuota quota;
    @Autowired private RecapPacing pacing;
    @Autowired private com.tcleaner.ai.OpenAiRecapService luna;
    @Autowired private RecapPasses passes;
    @Autowired private BotStars stars;
    private final AiVault vault;
    private final AiProviders providers;
    private final BotMessenger messenger;
    private final BotI18n i18n;
    private final BotUserUpserter users;
    private final AiValidationAdmission validationAdmission;
    private final Supplier<Instant> now;
    @org.springframework.beans.factory.annotation.Autowired
    private AiShorterExportService exportSources;
    @org.springframework.beans.factory.annotation.Autowired
    private ExportJobProducer exportJobs;

    BotAiFlow(AiVault vault, AiProviders providers, BotMessenger messenger,
              BotI18n i18n, BotUserUpserter users) {
        this(vault, providers, messenger, i18n, users, Instant::now, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BotAiFlow(AiVault vault, AiProviders providers, BotMessenger messenger,
                     BotI18n i18n, BotUserUpserter users, AiValidationAdmission validationAdmission) {
        this(vault, providers, messenger, i18n, users, Instant::now, validationAdmission);
    }

    BotAiFlow(AiVault vault, AiProviders providers, BotMessenger messenger,
              BotI18n i18n, BotUserUpserter users, Supplier<Instant> now) {
        this(vault, providers, messenger, i18n, users, now, null);
    }

    private BotAiFlow(AiVault vault, AiProviders providers, BotMessenger messenger,
              BotI18n i18n, BotUserUpserter users, Supplier<Instant> now,
              AiValidationAdmission validationAdmission) {
        this.vault = vault;
        this.providers = providers;
        this.messenger = messenger;
        this.i18n = i18n;
        this.users = users;
        this.now = now;
        this.validationAdmission = validationAdmission;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    private OwnerLock acquireReference(long owner) {
        return ownerLocks.compute(owner, (id, current) -> {
            OwnerLock entry = current == null ? new OwnerLock() : current;
            entry.users++;
            return entry;
        });
    }

    private OwnerLock lockOwner(long owner) {
        var lock = acquireReference(owner);
        lock.lock();
        return lock;
    }

    private void unlockOwner(long owner, OwnerLock lock) {
        lock.unlock();
        releaseReference(owner);
    }

    private void releaseReference(long owner) {
        ownerLocks.computeIfPresent(owner, (id, current) -> --current.users == 0 ? null : current);
    }

    static boolean isAiCallback(String data) {
        return data != null && data.startsWith(PREFIX);
    }

    boolean isInteractive(long owner) {
        return flows.containsKey(owner);
    }

    boolean canCancel(long owner) {
        return flows.containsKey(owner) || jobs.containsKey(owner) || managed() && quota.queued(owner);
    }

    public boolean callback(CallbackQuery query, Message message) {
        return callback(query, message, BotWorkAdmission.IMMEDIATE);
    }

    boolean callback(CallbackQuery query, Message message, BotWorkAdmission admission) {
        String data = query.getData();
        if (!isAiCallback(data)) {
            return false;
        }
        messenger.answerCallback(query.getId());
        long owner = query.getFrom().getId();
        if (owner <= 0 || !message.getChatId().equals(owner)) {
            return true;
        }
        OwnerLock lock = lockOwner(owner);
        try {
            return handleCallback(owner, data, message, admission);
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private boolean handleCallback(long owner, String data, Message message, BotWorkAdmission admission) {
        if (!vault.enabled()) {
            say(owner, "off");
            return true;
        }
        try {
            boolean answerCard = data.endsWith(":answer");
            if (answerCard) {
                data = data.substring(0, data.length() - ":answer".length());
            }
            String[] args = data.split(":", -1);
            String action = args[1];
            // Never edit the export document or the text of a completed answer.
            int messageId = message.hasText() && message.getMessageId() != null ? message.getMessageId() : 0;
            answerCard |= legacyAnswerCard(message);
            int screenId = answerCard && !"another".equals(action) ? 0 : messageId;
            // A successful support request restores the main menu on the same Telegram message.
            var keyboard = message.getReplyMarkup();
            if (stars != null && screenId > 0 && keyboard != null && keyboard.getKeyboard() != null
                    && keyboard.getKeyboard().stream().flatMap(List::stream)
                    .anyMatch(button -> BotKeyboards.FEEDBACK.equals(button.getCallbackData()))) {
                stars.resetNavigation(owner, screenId);
            }
            if (stars != null && screenId > 0 && ("ai:pass".equals(data) || "ai:plans".equals(data) || "ai:upgrades".equals(data))
                    && managed() && keyboard != null && keyboard.getKeyboard() != null
                    && keyboard.getKeyboard().stream().flatMap(List::stream)
                    .anyMatch(b -> String.valueOf(b.getCallbackData()).startsWith("ai:export:"))) {
                stars.startFromRecap(owner, screenId, new ResultCard(message.getText(), keyboard.getKeyboard()));
            }
            switch (action) {
                case "backrecap" -> {
                    var card = stars.takeRecap(owner, screenId);
                    if (card == null) say(owner, "expired");
                    else restoreRecap(owner, screenId, card);
                }
                case "usebot" -> {
                    if (managed() && vault.useService(owner, validatedId(args[2]))) showKeys(owner, screenId, null);
                    else say(owner, "expired");
                }
                case "plans", "upgrades", "plan", "sub" -> {
                    if (screenId > 0) stars.subscription(owner, data, screenId);
                    else if (!stars.subscription(owner, data) && "plans".equals(action)) {
                        // An old document cannot be edited like a text panel.
                        say(owner, "sales_paused");
                    }
                }
                case "dequeue" -> {
                    if (quota.cancel(owner, validatedId(args[2]))) {
                        screen(owner, screenId, label(owner, "cancelled"), List.of());
                    } else {
                        say(owner, "expired");
                    }
                }
                case "pass" -> showPass(owner, screenId, answerCard ? null : message.getReplyMarkup());
                case "buy" -> {
                    if (passes.salesOpen() && args[2].equals(RecapPasses.offerToken(owner, passes)) && passes.active(owner).isEmpty()) {
                        stars.invoice(owner);
                    } else {
                        showPass(owner, screenId, message.getReplyMarkup());
                    }
                }
                case "keys" -> {
                    Flow flow = flows.get(owner);
                    if (flow != null && flow.exportId == null && flow.screenId == screenId) {
                        clear(owner);
                    }
                    showKeys(owner, screenId, null);
                }
                case "large" -> say(owner, "too_large");
                case "stopload" -> {
                    Flow loading = flows.get(owner);
                    if (loading != null && loading.step == Step.LOADING && loading.nonce.equals(args[2])) {
                        clear(owner);
                    } else {
                        say(owner, "expired");
                    }
                }
                case "add" -> chooseProvider(owner, screenId);
                case "cancelkey" -> {
                    Flow flow = flows.get(owner);
                    if (flow != null && flow.exportId == null && flow.nonce.equals(args[2])
                            && flow.screenId == screenId) {
                        clear(owner);
                        finishKeyScreen(owner, flow, null);
                    } else {
                        say(owner, "expired");
                    }
                }
                case "retry", "redeliver", "another", "recovermodel", "otherkey" ->
                        recover(owner, args[2], action, admission, screenId, message);
                case "cancelrecap" -> {
                    Job job = jobs.get(owner);
                    if (job != null && job.id.equals(args[2])) {
                        notifyCancellation(owner, stopAnalysis(owner), false);
                    } else {
                        say(owner, "expired");
                    }
                }
                case "smaller" -> smaller(owner, validatedId(args[2]), args.length == 4 ? args[3] : null, admission, screenId);
                case "export" -> {
                    String export = validatedId(args[2]);
                    if (answerCard) rememberLegacyAnswer(owner, export, messageId);
                    openExport(owner, export, screenId);
                }
                case "offer" -> requestSnapshot(owner, validatedId(args[2]), message);
                case "rename" -> {
                    var rename = new Flow(Step.RENAME, now.get());
                    rename.expectedRevision = validatedId(args[2]);
                    if (vault.credentials(owner).stream().noneMatch(c -> c.revision().equals(rename.expectedRevision))) {
                        throw new AiVault.Unavailable();
                    }
                    rename.screenId = screenId;
                    replace(owner, rename);
                    rename.replyPromptId = messenger.askSensitiveReply(owner, label(owner, "name_prompt"));
                    if (rename.replyPromptId <= 0) {
                        clear(owner);
                        say(owner, "unavailable");
                    }
                }
                case "replace" -> {
                    String revision = validatedId(args[3]);
                    if (hasRevision(owner, args[2], revision)) {
                        beginKey(owner, args[2], revision, screenId);
                    } else {
                        say(owner, "expired");
                    }
                }
                case "configure" -> {
                    configureSaved(owner, args[2], validatedId(args[3]), screenId);
                }
                case "default" -> setDefault(owner, args[2], validatedId(args[3]), screenId);
                case "remove" -> confirmRemoval(owner, args[2], validatedId(args[3]), screenId);
                default -> {
                    Flow flow = flows.get(owner);
                    if (flow == null || flow.cancelled || flow.expired(now.get()) || !flow.nonce.equals(args[2])
                            || (flow.screenId > 0 && flow.screenId != screenId)) {
                        staleAction(owner, screenId, action, flow, message.getReplyMarkup());
                    } else {
                        String arg = args.length == 4 ? args[3] : "";
                        if (flow.step == ACTION_STAGES.get(action) && flow.exportId != null
                                && RECAP_SCREEN_ACTIONS.contains(action)) {
                            flow.screenId = screenId;
                        }
                        handleAction(owner, flow, action, arg, admission);
                    }
                }
            }
        } catch (RuntimeException ex) {
            say(owner, "unavailable");
        }
        return true;
    }

    private void staleAction(long owner, int screenId, String action, Flow flow, InlineKeyboardMarkup markup) {
        // A delayed tap must never overwrite a newer choice or an in-flight job.
        if (screenId <= 0 || !RECAP_SCREEN_ACTIONS.contains(action) || jobs.containsKey(owner)
                || (flow == null ? markup == null : flow.screenId != screenId || !flow.expired(now.get()))) {
            say(owner, "expired");
            return;
        }
        var rows = new ArrayList<InlineKeyboardRow>();
        String notice = label(owner, "expired");
        if (flow != null && flow.exportId != null) {
            rows.add(row(label(owner, "return_export"), "ai:export:" + flow.exportId));
            notice = label(owner, "recap_followup");
            clear(owner);
        }
        var lang = language(owner);
        rows.add(row(i18n.msg(lang, "bot.settings.title"), ExportBot.CB_SETTINGS_OPEN));
        rows.add(row(i18n.msg(lang, "bot.button.main_menu"), BotKeyboards.SETTINGS_BACK));
        screen(owner, screenId, notice, rows);
    }

    private static String validatedId(String id) {
        if (!id.matches(ID_PATTERN)) {
            throw new AiVault.Unavailable();
        }
        return id;
    }

    private void confirmRemoval(long owner, String provider, String revision, int screenId) {
        if (vault.credentials(owner).stream().noneMatch(key -> key.provider().equals(provider)
                && key.revision().equals(revision))) {
            say(owner, "expired");
            return;
        }
        Flow flow = new Flow(Step.REMOVE, now.get());
        flow.provider = provider;
        flow.expectedRevision = revision;
        flow.screenId = screenId;
        replace(owner, flow);
        String providerName = AiProviders.supportsRecap(provider) ? providers.get(provider).label() : provider;
        String name = vault.connections(owner).stream().filter(c -> c.credential().revision().equals(revision))
                .map(c -> keyLabel(c, providerName)).findFirst().orElse(providerName);
        screen(owner, screenId, label(owner, "confirm_delete", name), List.of(
                row(label(owner, "remove"), action(flow, "delete", "")),
                row(backLabel(owner), "ai:keys")));
    }

    private void removeKey(long owner, String provider, String revision, int screenId) {
        String result;
        if (vault.delete(owner, provider, revision)) {
            clear(owner);
            result = "deleted";
        } else {
            result = "expired";
        }
        showKeysResult(owner, screenId, result);
    }

    public boolean message(Message message) {
        return message(message, BotWorkAdmission.IMMEDIATE);
    }

    boolean message(Message message, BotWorkAdmission admission) {
        if (message.getFrom() == null) {
            return false;
        }
        long owner = message.getFrom().getId();
        if (owner <= 0 || !message.getChatId().equals(owner)) {
            return false;
        }
        OwnerLock lock = lockOwner(owner);
        try {
            return handleMessage(owner, message, admission);
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private boolean handleMessage(long owner, Message message, BotWorkAdmission admission) {
        String text = message.hasText() ? message.getText().strip() : null;
        if (text != null && text.startsWith("/")) {
            if (text.equals("/start") || text.equals("/settings")) {
                clear(owner);
            }
            return false;
        }
        Flow flow = flows.get(owner);
        boolean isReply = flow != null && flow.replyPromptId > 0 && message.getReplyToMessage() != null
                && java.util.Objects.equals(message.getReplyToMessage().getMessageId(), flow.replyPromptId);
        if (flow != null && flow.expired(now.get())) {
            clear(owner);
            if (flow.step == Step.KEY && isReply) {
                messenger.deleteSensitiveMessage(owner, message.getMessageId());
                say(owner, "expired");
                return true;
            }
            flow = null;
        }
        // The choice card doubles as the instruction prompt. Unlike ForceReply it must
        // survive cleanup: the same message becomes the confirmation or progress card.
        boolean direct = flow != null && flow.step == Step.RECAP_CHOICE && flow.acceptsInstruction
                && flow.screenId > 0 && message.getReplyToMessage() != null
                && java.util.Objects.equals(message.getReplyToMessage().getMessageId(), flow.screenId);
        if (!direct && (flow == null || !isReply
                || flow.step != Step.KEY && flow.step != Step.INSTRUCTION && flow.step != Step.SEARCH && flow.step != Step.RENAME)) {
            if (AiProviders.recognizableKey(text)) {
                messenger.deleteSensitiveMessage(owner, message.getMessageId());
                say(owner, "key_outside");
                return true;
            }
            return false;
        }
        try {
            if (flow.step == Step.KEY) {
                boolean removed = messenger.deleteSensitiveMessage(owner, message.getMessageId());
                int promptId = flow.replyPromptId;
                flow.replyPromptId = 0;
                if (promptId > 0) {
                    messenger.deleteSensitiveMessage(owner, promptId);
                }
                if (!removed) {
                    clear(owner);
                    send(owner, label(owner, "delete_key_message_failed"),
                            List.of(row(label(owner, "add"), "ai:add")));
                    return true;
                }
                receiveKey(owner, flow, text);
            } else if (AiProviders.recognizableKey(text)) {
                messenger.deleteSensitiveMessage(owner, message.getMessageId());
                say(owner, "key_outside");
            } else if (flow.step == Step.RENAME) {
                if (vault.rename(owner, flow.expectedRevision, text)) {
                    clear(owner);
                    showKeys(owner, 0, null);
                } else {
                    say(owner, "name_prompt");
                }
            } else if (flow.step == Step.SEARCH) {
                flow.screenId = 0;
                finishSearch(owner, flow, text);
            } else if (text != null && !text.isBlank() && text.length() <= 2_000) {
                flow.question = true;
                startRecap(owner, flow, text, admission);
            } else {
                say(owner, "instruction_invalid");
            }
        } catch (RuntimeException ex) {
            say(owner, "unavailable");
        }
        return true;
    }

    private static String returnToExport(Flow flow) {
        if (flow.recoveryId == null) {
            return "ai:export:" + flow.exportId;
        }
        return (flow.newQuestion ? "ai:another:" : "ai:otherkey:") + flow.recoveryId;
    }

    private void chooseProvider(long owner, int screenId) {
        Flow source = flows.get(owner);
        Flow flow = new Flow(Step.PROVIDER, now.get());
        flow.screenId = screenId;
        if (source != null && source.step == Step.RECAP_PROFILE && source.screenId == screenId && isCurrent(owner, source)) {
            flow.setupParent = source;
        }
        replace(owner, flow);
        List<InlineKeyboardRow> rows = new ArrayList<>(providers.adapters().stream()
                .filter(p -> AiProviders.supportsRecap(p.id()))
                .map(p -> row(p.label(), action(flow, "issuer", p.id()))).toList());
        rows.add(row(backLabel(owner), "ai:cancelkey:" + flow.nonce));
        screen(owner, screenId, label(owner, "issuer"), rows);
    }

    private boolean hasRevision(long owner, String provider, String revision) {
        return vault.credentials(owner).stream().anyMatch(key -> key.provider().equals(provider)
                && key.revision().equals(revision));
    }

    private void beginKey(long owner, Flow flow, String provider) {
        beginKey(owner, provider, null, flow.screenId);
    }

    private void beginKey(long owner, String provider, String expectedRevision, int screenId) {
        beginKey(owner, provider, expectedRevision, screenId, null);
    }

    private void beginKey(long owner, String provider, String expectedRevision, int screenId, String notice) {
        if (!AiProviders.supportsRecap(provider)) {
            throw new AiVault.Unavailable();
        }
        Flow flow = new Flow(Step.KEY, now.get());
        flow.screenId = screenId;
        flow.provider = provider;
        flow.expectedRevision = expectedRevision;
        Flow previous = flows.get(owner);
        if (previous != null && previous.screenId == screenId && isCurrent(owner, previous)) {
            flow.setupParent = previous.setupParent;
        }
        replace(owner, flow);
        flow.replyPromptId = messenger.askSensitiveReply(owner, label(owner, "send_key"));
        if (flow.replyPromptId <= 0) {
            clear(owner);
            finishKeyScreen(owner, flow, "unavailable");
        } else {
            String controls = label(owner, "key_prompt_controls");
            screen(owner, screenId, notice == null ? controls : label(owner, notice) + "\n\n" + controls,
                    keyCancelRows(owner, flow));
        }
    }

    static String keyLabel(AiVault.Connection connection, String provider) {
        String name = connection.label();
        return provider + " · " + (name.isBlank() ? "#" + connection.id().substring(0, 5) : name);
    }

    private void showKeys(long owner, int screenId, String notice) {
        List<InlineKeyboardRow> rows = new ArrayList<>();
        rows.add(row(label(owner, "add"), "ai:add"));
        var active = vault.activeProfile(owner);
        var profiles = vault.profiles(owner);
        if (managed() && active.isPresent()) {
            rows.add(row(label(owner, "service"), "ai:usebot:" + active.get().credential().revision()));
        }
        for (var connection : vault.connections(owner)) {
            var key = connection.credential();
            var profile = profiles.stream().filter(p -> p.credential().equals(key)).findFirst();
            if (AiProviders.supportsRecap(key.provider())) {
                String provider = providers.get(key.provider()).label();
                boolean isDefault = profile.isPresent()
                        && active.filter(p -> p.credential().equals(key)).isPresent();
                String title = keyLabel(connection, provider + profile.map(p -> " · " + p.displayName())
                        .orElse(" · " + label(owner, "models")));
                if (isDefault) {
                    title = "✅ " + title;
                }
                rows.add(row(telegramButtonLabel(title), "ai:configure:" + key.provider() + ":" + key.revision()));
                var controls = new InlineKeyboardRow();
                if (profile.isPresent() && !isDefault) {
                    controls.add(button(label(owner, "make_default"), "ai:default:" + key.provider() + ":" + key.revision()));
                }
                controls.add(button(label(owner, "rename"), "ai:rename:" + key.revision()));
                controls.add(button(label(owner, "replace"), "ai:replace:" + key.provider() + ":" + key.revision()));
                controls.add(button(label(owner, "remove"), "ai:remove:" + key.provider() + ":" + key.revision()));
                rows.add(controls);
            } else {
                rows.add(row(label(owner, "remove_retired"),
                        "ai:remove:" + key.provider() + ":" + key.revision()));
            }
        }
        if (stars != null) stars.visit(owner, screenId, "ai:keys");
        String back = stars == null ? null : stars.backAction(owner, screenId, null);
        rows.add(row(backLabel(owner), back != null ? back : ExportBot.CB_SETTINGS_OPEN));
        screen(owner, screenId, notice == null ? label(owner, "keys_title")
                : label(owner, notice) + "\n\n" + label(owner, "keys_title"), rows);
    }

    private void configureSaved(long owner, String provider, String revision, int screenId) {
        if (!AiProviders.supportsRecap(provider)) {
            throw new AiVault.Unavailable();
        }
        var key = vault.credentials(owner).stream()
                .filter(c -> c.provider().equals(provider) && c.revision().equals(revision))
                .findFirst().orElseThrow(AiVault.Unavailable::new);
        Flow flow = new Flow(Step.KEY, now.get());
        flow.screenId = screenId;
        flow.provider = provider;
        flow.expectedRevision = revision;
        flow.credential = key;
        flow.currentModel = vault.profiles(owner).stream().filter(p -> p.credential().equals(key))
                .map(AiVault.Profile::modelId).findFirst().orElse(null);
        replace(owner, flow);
        verify(owner, flow, provider, vault.openKey(owner, key));
    }

    private void setDefault(long owner, String provider, String revision, int screenId) {
        showKeysResult(owner, screenId, vault.setDefault(owner, provider, validatedId(revision))
                ? "default_saved" : "expired");
    }

    private void receiveKey(long owner, Flow flow, String value) {
        if (!AiProviders.accepts(flow.provider, value)) {
            restartKeyInput(owner, flow, "invalid_key");
            return;
        }
        verify(owner, flow, flow.provider, value.getBytes(StandardCharsets.US_ASCII));
    }

    private static String binding(long owner, Flow flow) {
        return "pending:" + owner + ":" + flow.bindingId;
    }

    private void verify(long owner, Flow flow, String provider, byte[] input) {
        flow.step = Step.VERIFY;
        // Queued work holds an encrypted candidate only, never a clear key.
        byte[] sealed;
        try {
            sealed = vault.seal(input, binding(owner, flow));
        } finally {
            Arrays.fill(input, (byte) 0);
        }
        discardPending(flow);
        flow.pendingKey = sealed.clone();
        try {
            keyChecks.execute(() -> loadModels(owner, flow, provider, sealed));
            keyStatus(owner, flow, "checking");
        } catch (RejectedExecutionException ex) {
            Arrays.fill(sealed, (byte) 0);
            showCatalogRetry(owner, flow, "busy");
        }
    }

    private void loadModels(long owner, Flow flow, String provider, byte[] sealed) {
        try {
            OwnerLock ownerLock0 = lockOwner(owner);
            try {
                if (!isCurrent(owner, flow)) {
                    return;
                }
            } finally {
                unlockOwner(owner, ownerLock0);
            }
            byte[] key = vault.open(sealed, binding(owner, flow));
            try {
                var adapter = providers.get(provider);
                List<AiProviders.Model> models;
                if (validationAdmission == null) {
                    var catalog = adapter.listTextCatalog(key);
                    if (catalog.state() == AiProviders.CatalogState.FORBIDDEN) {
                        catalogForbidden(owner, flow);
                        return;
                    }
                    models = catalog.models();
                } else {
                    var decision = validationAdmission.acquire(owner, provider);
                    if (!decision.admitted()) {
                        keyFailure(owner, flow, "busy");
                        return;
                    }
                    try (var lease = decision.lease()) {
                        var catalog = adapter.listTextCatalog(key);
                        if (catalog.state() == AiProviders.CatalogState.FORBIDDEN) {
                            catalogForbidden(owner, flow);
                            return;
                        }
                        models = catalog.models();
                    }
                }
                OwnerLock ownerLock1 = lockOwner(owner);
                try {
                    if (!isCurrent(owner, flow)) {
                        return;
                    }
                    if (models.isEmpty()) {
                        clear(owner);
                        finishKeyScreen(owner, flow, "no_models");
                    } else {
                        flow.availableModels = models;
                        showModels(owner, flow, 0);
                    }
                } finally {
                    unlockOwner(owner, ownerLock1);
                }
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } catch (AiProviders.Failure ex) {
            LOG.info("Key setup failed stage=catalog provider={} error={} status={} diagnostic={}",
                    provider, ex.error(), ex.providerStatus(), ex.diagnosticCode());
            if (ex.error() == AiProviders.Error.CATALOG_FORBIDDEN) {
                catalogForbidden(owner, flow);
            } else {
                keyFailure(owner, flow, "error_" + ex.error().name().toLowerCase(java.util.Locale.ROOT));
            }
        } catch (RuntimeException ex) {
            keyFailure(owner, flow, "unavailable");
        } finally {
            Arrays.fill(sealed, (byte) 0);
        }
    }

    private boolean isCurrent(long owner, Flow flow) {
        return flows.get(owner) == flow && !flow.cancelled && !flow.expired(now.get());
    }

    private void saveVerified(long owner, Flow flow, String provider, byte[] key) {
        if (!vault.saveConnection(owner, provider, flow.expectedRevision, key, flow.model)) {
            clear(owner);
            finishKeyScreen(owner, flow, flow.expectedRevision == null ? "already_saved" : "expired");
            return;
        }
        clear(owner);
        finishKeyScreen(owner, flow, "saved");
    }

    private void chooseModel(long owner, Flow flow, AiProviders.Model model) {
        var levels = "openai".equals(flow.provider) ? AiProviders.efforts(model.id()) : List.<String>of();
        if (levels.isEmpty()) {
            finishModel(owner, flow, model);
            return;
        }
        flow.candidate = model;
        flow.nonce = UUID.randomUUID().toString();
        flow.step = Step.EFFORT;
        List<InlineKeyboardRow> rows = new ArrayList<>();
        for (String level : levels) rows.add(row(level, action(flow, "effort", level)));
        rows.add(row(backLabel(owner), action(flow, "effortback", "")));
        screen(owner, flow.screenId, label(owner, "effort", model.id()), rows);
    }

    private void finishModel(long owner, Flow flow, AiProviders.Model model) {
        if (flow.exportId == null) {
            offerProbe(owner, flow, model);
        } else {
            flow.model = model;
            showRecapChoice(owner, flow);
        }
    }

    private void offerProbe(long owner, Flow flow, AiProviders.Model model) {
        flow.model = model;
        flow.step = Step.PROBE;
        flow.probeAction = "probe";
        flow.extendedProbe = false;
        var provider = providers.get(flow.provider);
        String price = model.inputPrice() == null || model.outputPrice() == null
                ? label(owner, "unknown_price")
                : label(owner, "probe_rates", model.inputPrice().toPlainString(), model.outputPrice().toPlainString());
        screen(owner, flow.screenId, label(owner, "probe_prompt", provider.label(), model.displayName(), price,
                Integer.toString(AiProviders.probeOutputTokens(flow.provider, model))),
                List.of(row(label(owner, "probe"), action(flow, "probe", Integer.toString(++flow.probeRevision))),
                        row("🤖 " + label(owner, "models"), action(flow, "backmodels", ""))));
    }

    private void dispatchProbe(long owner, Flow flow) {
        try {
            keyChecks.execute(() -> probeAndSave(owner, flow));
            flow.step = Step.VERIFY;
            keyStatus(owner, flow, "checking");
        } catch (RejectedExecutionException ex) {
            showProbeRetry(owner, flow, "busy");
        }
    }

    private void runProbe(Flow flow, byte[] key) {
        var adapter = providers.get(flow.provider);
        if (flow.extendedProbe) {
            adapter.probeExtendedRecap(key, flow.model);
        } else {
            adapter.probeRecap(key, flow.model);
        }
    }

    // Called with the owner lock held. Check again after waiting for shared admission,
    // before spending the user's probe budget on a revision that cannot be saved.
    private boolean canProbe(long owner, Flow flow) {
        if (!isCurrent(owner, flow)) {
            return false;
        }
        if (flow.expectedRevision != null && !hasRevision(owner, flow.provider, flow.expectedRevision)) {
            clear(owner);
            finishKeyScreen(owner, flow, "expired");
            return false;
        }
        return true;
    }

    private void probeAndSave(long owner, Flow flow) {
        try {
            byte[] key;
            OwnerLock ownerLock0 = lockOwner(owner);
            try {
                if (!canProbe(owner, flow)) {
                    return;
                }
                key = vault.open(flow.pendingKey, binding(owner, flow));
            } finally {
                unlockOwner(owner, ownerLock0);
            }
            try {
                if (validationAdmission == null) {
                    runProbe(flow, key);
                } else {
                    var decision = validationAdmission.acquireProbe(owner, flow.provider);
                    if (!decision.admitted()) {
                        probeAdmissionDenied(owner, flow);
                        return;
                    }
                    try (var lease = decision.lease()) {
                        OwnerLock ownerLock1 = lockOwner(owner);
                        try {
                            if (!canProbe(owner, flow)) {
                                return;
                            }
                        } finally {
                            unlockOwner(owner, ownerLock1);
                        }
                        runProbe(flow, key);
                    }
                }
                OwnerLock ownerLock1 = lockOwner(owner);
                try {
                    if (isCurrent(owner, flow)) {
                        saveVerified(owner, flow, flow.provider, key);
                    }
                } finally {
                    unlockOwner(owner, ownerLock1);
                }
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } catch (AiProviders.Failure ex) {
            LOG.info("Key setup failed stage=probe provider={} error={} status={} diagnostic={}",
                    flow.provider, ex.error(), ex.providerStatus(), ex.diagnosticCode());
            probeFailure(owner, flow, "error_" + ex.error().name().toLowerCase(java.util.Locale.ROOT),
                    ex.error() == AiProviders.Error.AUTH);
        } catch (RuntimeException ex) {
            probeFailure(owner, flow, "unavailable", false);
        }
    }

    private void probeAdmissionDenied(long owner, Flow flow) {
        OwnerLock lock = lockOwner(owner);
        try {
            if (isCurrent(owner, flow)) {
                flow.step = Step.PROBE;
                showProbeRetry(owner, flow, "busy");
            }
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private void keyFailure(long owner, Flow flow, String key) {
        OwnerLock lock = lockOwner(owner);
        try {
            if (isCurrent(owner, flow)) {
                if ("error_auth".equals(key)) {
                    restartKeyInput(owner, flow, key);
                } else {
                    showCatalogRetry(owner, flow, key);
                }
            }
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private void probeFailure(long owner, Flow flow, String key, boolean authorizationFailure) {
        OwnerLock lock = lockOwner(owner);
        try {
            if (isCurrent(owner, flow)) {
                if (authorizationFailure) {
                    restartKeyInput(owner, flow, key);
                } else {
                    showProbeRetry(owner, flow, key);
                }
            }
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private void showCatalogRetry(long owner, Flow flow, String messageKey) {
        flow.step = Step.CATALOG_RETRY;
        screen(owner, flow.screenId, label(owner, messageKey), List.of(
                row(label(owner, "retry"), action(flow, "retrymodels", "")),
                row(label(owner, "cancel_action"), "ai:cancelkey:" + flow.nonce)));
    }

    private void showProbeRetry(long owner, Flow flow, String messageKey) {
        flow.step = Step.PROBE;
        List<InlineKeyboardRow> rows = new ArrayList<>();
        int larger = AiProviders.extendedProbeOutputTokens(flow.model);
        boolean limited = "error_output_limit".equals(messageKey);
        flow.probeAction = null;
        if (!limited || (!flow.extendedProbe && AiProviders.probeOutputTokens(flow.provider, flow.model) < larger)) {
            flow.probeAction = limited ? "extended" : "retryprobe";
            String title = limited || flow.extendedProbe
                    ? label(owner, "extended_probe", Integer.toString(larger)) : label(owner, "regenerate");
            rows.add(row(title, action(flow, flow.probeAction, Integer.toString(++flow.probeRevision))));
        }
        rows.add(row("🤖 " + label(owner, "models"), action(flow, "backmodels", "")));
        rows.add(row(label(owner, "cancel_action"), "ai:cancelkey:" + flow.nonce));
        screen(owner, flow.screenId, label(owner, messageKey), rows);
    }

    private void retryModels(long owner, Flow flow) {
        if (flow.pendingKey == null) {
            clear(owner);
            finishKeyScreen(owner, flow, "expired");
            return;
        }
        flow.step = Step.VERIFY;
        byte[] sealed = flow.pendingKey.clone();
        try {
            keyChecks.execute(() -> loadModels(owner, flow, flow.provider, sealed));
            keyStatus(owner, flow, "checking");
        } catch (RejectedExecutionException ex) {
            Arrays.fill(sealed, (byte) 0);
            showCatalogRetry(owner, flow, "busy");
        }
    }

    private void catalogForbidden(long owner, Flow flow) {
        OwnerLock lock = lockOwner(owner);
        try {
            if (isCurrent(owner, flow)) {
                clear(owner);
                finishKeyScreen(owner, flow, "catalog_forbidden");
            }
        } finally {
            unlockOwner(owner, lock);
        }
    }

    public void scheduleRecap(long owner, long subscription, String task, String id, int message, String fileId) {
        if (!vault.enabled()) return;
        var settings = schedules.claim(owner, subscription, task);
        if (settings.isEmpty()) return;
        try {
            scheduledDownloads.execute(() -> {
                try {
                    byte[] content = messenger.readExportDocument(fileId, vault.offerSize(owner, id, message));
                    try {
                        vault.materialize(owner, id, message, content);
                    } finally {
                        Arrays.fill(content, (byte) 0);
                    }
                    var lock = lockOwner(owner);
                    try {
                        startScheduled(owner, subscription, id, content.length, settings.get());
                    } finally {
                        unlockOwner(owner, lock);
                    }
                } catch (RuntimeException failure) {
                    say(owner, "scheduled_failed");
                }
            });
        } catch (RejectedExecutionException full) {
            say(owner, "busy");
        }
    }

    @Override
    public void start(long owner, long subscriptionId, String taskId, String exportId, int size,
                      ScheduledRecaps.Settings settings) {
        OwnerLock lock = lockOwner(owner);
        try {
            startScheduled(owner, subscriptionId, exportId, size, settings);
        } finally {
            unlockOwner(owner, lock);
        }
    }

    @Override
    public boolean active(long owner, String exportId) {
        OwnerLock lock = lockOwner(owner);
        try {
            Job current = jobs.get(owner);
            return (current != null && exportId.equals(current.scheduledExport))
                    || quota.queuedExport(owner, exportId);
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private boolean silentRun(long owner, String export) {
        return scheduledResults != null && scheduledResults.contains(owner, export);
    }

    private void startScheduled(long owner, long subscription, String id, int size, ScheduledRecaps.Settings settings) {
        boolean busy = jobs.containsKey(owner) || quota.queued(owner);
        boolean pending = vault.pendingDelivery(owner, id).isPresent();
        if (busy || pending) {
            if (!silentRun(owner, id)) {
                say(owner, "busy");
                return;
            }
            // A second start must not overwrite this export's job or its unsent answer.
            if (pending || active(owner, id)) throw new AiVault.Unavailable();
        }
        var flow = new Flow(Step.RECAP_CHOICE, now.get());
        flow.schedule = new ScheduledRecaps.Dispatch(settings.revision(), settings.run().getEpochSecond());
        flow.exportId = id;
        flow.instruction = schedules.instruction(owner, subscription, settings,
                AiAnalysis.briefInstruction(language(owner).getLocale().getDisplayLanguage(java.util.Locale.ENGLISH)));
        var profile = settings.keyId() == null ? activeProfile(owner)
                : java.util.Optional.of(vault.namedProfile(owner, settings.keyId()).orElseThrow(AiVault.Unavailable::new));
        if (profile.isPresent()) {
            useProfile(flow, profile.get());
            if (busy) scheduledFailure(owner, flow, "error_overload");
            else dispatch(owner, flow, BotWorkAdmission.IMMEDIATE);
            return;
        }
        if (!managed() || vault.hasPersonalDefault(owner)) throw new AiVault.Unavailable();
        var pass = access(owner).orElseThrow(AiVault.Unavailable::new);
        if (size > pass.maxBytes()) {
            if (!silentRun(owner, id)) throw new AiVault.Unavailable();
            scheduledFailure(owner, flow, "too_large");
            return;
        }
        if (pass.remaining() <= 0) {
            if (!silentRun(owner, id) || !emptyBalance(pass)) throw new AiVault.Unavailable();
            scheduledFailure(owner, flow, "tokens_exhausted");
            return;
        }
        flow.model = new AiProviders.Model("managed", pass.maxBytes(), null, null);
        if (!busy) {
            int ceiling = RecapPasses.FREE.equals(pass.id()) || quota.legacy(pass) ? 1 : Math.min(12, pass.remaining());
            try {
                quota.enqueue(owner, pass, id, flow.instruction, flow.model, false, false, ceiling, 0, flow.schedule);
                return;
            } catch (RecapQuota.QueueFull full) {
                if (!silentRun(owner, id)) throw full;
            }
        }
        flow.credential = new AiVault.Credential("managed", pass.id(), true);
        scheduledFailure(owner, flow, "error_overload");
    }

    private void requestSnapshot(long owner, String id, Message message) {
        int messageId = message.getMessageId();
        // The file offer may expire before its later encrypted snapshot.
        // Match the exact original Telegram message before resuming delivery.
        boolean bound = AiVault.offerId(owner, messageId).equals(id) || vault.matchesDocument(owner, id, messageId);
        if (bound && offerPendingDelivery(owner, id, 0)) return;
        // A confirmed Telegram callback can finish a binding whose HTTP reply
        // was lost. The private chat and owner were checked before dispatch.
        if (!bound && message.getDocument() != null) {
            vault.bindOffer(owner, id, messageId);
        }
        int bytes = vault.offerSize(owner, id, messageId);
        SnapshotDownload pending = snapshotDownloads.get(id);
        if (pending != null) {
            if (pending.isCancelled()) {
                say(owner, "busy");
            }
            return;
        }
        if (vault.hasSnapshot(owner, id)) {
            openExport(owner, id);
            return;
        }
        if (message.getDocument() == null || message.getDocument().getFileId() == null) {
            throw new AiVault.Unavailable();
        }
        String fileId = message.getDocument().getFileId();
        Flow loading = new Flow(Step.LOADING, now.get());
        loading.download = new SnapshotDownload(id, () -> loadSnapshot(owner, id, messageId, fileId, bytes, loading));
        snapshotDownloads.put(id, loading.download);
        try {
            requests.execute(loading.download);
        } catch (RejectedExecutionException ex) {
            snapshotDownloads.remove(id, loading.download);
            say(owner, "busy");
            return;
        }
        try {
            replace(owner, loading);
            var keyboard = InlineKeyboardMarkup.builder()
                    .keyboardRow(row(label(owner, "cancel_action"), action(loading, "stopload", ""))).build();
            loading.screenId = messenger.sendAiStatusGetId(owner, label(owner, "loading"), keyboard);
        } catch (RuntimeException ex) {
            loading.download.cancelDownload();
            throw ex;
        }
    }

    private void loadSnapshot(long owner, String id, int messageId, String fileId, int bytes, Flow loading) {
        try {
            OwnerLock ownerLock0 = lockOwner(owner);
            try {
                if (!isCurrent(owner, loading)) {
                    return;
                }
            } finally {
                unlockOwner(owner, ownerLock0);
            }
            byte[] content = messenger.readExportDocument(fileId, bytes);
            try {
                OwnerLock ownerLock1 = lockOwner(owner);
                try {
                    if (isCurrent(owner, loading)) {
                        loading.download = null;
                        vault.materialize(owner, id, messageId, content);
                        openExport(owner, id, loading.screenId);
                    }
                } finally {
                    unlockOwner(owner, ownerLock1);
                }
            } finally {
                Arrays.fill(content, (byte) 0);
            }
        } catch (AiVault.SnapshotQuotaExceeded ex) {
            reportSnapshotFailure(owner, loading, "snapshot_quota");
        } catch (RuntimeException ex) {
            reportSnapshotFailure(owner, loading, "unavailable");
        }
    }

    private void reportSnapshotFailure(long owner, Flow loading, String reason) {
        OwnerLock lock = lockOwner(owner);
        try {
            if (isCurrent(owner, loading)) {
                loading.download = null;
                clear(owner);
                if (loading.screenId > 0) {
                    screen(owner, loading.screenId, label(owner, reason), List.of(
                            row(i18n.msg(language(owner), "bot.button.main_menu"), BotKeyboards.SETTINGS_BACK)));
                } else {
                    say(owner, reason);
                }
            }
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private java.util.Optional<AiVault.Profile> activeProfile(long owner) {
        return vault.activeProfile(owner).filter(p -> AiProviders.supportsRecap(p.credential().provider()));
    }

    private boolean managed() {
        return passes != null && passes.recurringEnabled() && luna != null && luna.enabled();
    }

    private java.util.Optional<RecapPasses.Pass> access(long owner) {
        if (passes == null) return java.util.Optional.empty();
        if (!managed()) return passes.access(owner);
        var paid = passes.active(owner);
        if (paid.filter(p -> RecapPasses.GOD.equals(p.id())).isPresent()) return paid;
        var free = quota.free(owner);
        return free.remaining() > 0 ? java.util.Optional.of(free) : paid.or(() -> java.util.Optional.of(free));
    }

    private boolean emptyBalance(RecapPasses.Pass pass) {
        return !RecapPasses.GOD.equals(pass.id()) && pass.remaining() <= 0
                && (!RecapPasses.FREE.equals(pass.id()) || quota.freeEnabled());
    }

    private boolean scheduledBalanceEmpty(long owner, Job job, Flow flow) {
        return job.silent && flow.access != null && !flow.bonus && access(owner).filter(this::emptyBalance)
                .filter(p -> RecapPasses.GOD.equals(flow.access.id()) || p.id().equals(flow.access.id())
                        || (!p.buckets().isEmpty() && !flow.access.buckets().isEmpty())).isPresent();
    }

    private boolean included(long owner, Flow flow) {
        return managed() && flow.access != null && RecapPasses.FREE.equals(flow.access.id())
                && (flow.newQuestion || flow.question) && quota.freeEnabled() && quota.bonus(owner, flow.exportId);
    }

    private String freeLimit(long owner, RecapPasses.Pass pass, boolean salesOpen) {
        if (!quota.freeEnabled() || pass.expires() == 0) {
            return label(owner, "free_paused") + (salesOpen ? "" : "\n" + label(owner, "sales_soon"));
        }
        String reset = balanceDate(pass.expires());
        return label(owner, salesOpen ? "free_exhausted" : "free_exhausted_soon", reset);
    }

    private static String balanceDate(long seconds) {
        return java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
                .withZone(java.time.ZoneId.of("Europe/Moscow")).format(Instant.ofEpochSecond(seconds));
    }

    private String balance(long owner, int count) {
        var lang = language(owner);
        String[] forms = i18n.msg(lang, "bot.ai.paid_total", count).split("\\|");
        if (lang == BotLanguage.RU && count % 100 / 10 != 1) {
            return switch (count % 10) {
                case 1 -> forms[0];
                case 2, 3, 4 -> forms[1];
                default -> forms[2];
            };
        }
        return count == 1 ? forms[0] : forms[forms.length - 1];
    }

    private String profile(long owner, RecapPasses.Pass pass) {
        if (RecapPasses.GOD.equals(pass.id())) return "∞";
        String balance = balance(owner, pass.remaining());
        if (pass.expires() == 0) return balance;
        if (RecapPasses.FREE.equals(pass.id())) {
            return balance + "\n" + label(owner, "free_profile", balanceDate(pass.expires()));
        }
        var state = stars == null ? null : stars.subscriptionState(owner);
        if (state != null && !state.cancelled()) {
            return balance + "\n" + label(owner, "paid_profile", balanceDate(state.expires()));
        }
        return balance + "\n" + label(owner, "access_until", balanceDate(pass.expires()));
    }

    private void queue(long owner, Flow flow, BotWorkAdmission admission) {
        if (quota.pendingExport(owner).filter(id -> offerPendingDelivery(owner, id, flow.screenId)).isPresent()) return;
        if (jobs.containsKey(owner) || quota.queued(owner)) {
            say(owner, "busy");
            return;
        }
        String id = admission.start(() -> quota.enqueue(owner, flow.access, flow.exportId, flow.instruction,
                flow.model, flow.question, flow.bonus, flow.ceiling, flow.screenId, null, flow.newQuestion));
        if (id == null) return;
        clear(owner);
        String waiting = label(owner, "waiting");
        var keyboard = markup(List.of(row(label(owner, "cancel_action"), "ai:dequeue:" + id)));
        if (flow.screenId <= 0 || messenger.tryEditMessageWithOutcome(owner, flow.screenId, waiting, keyboard)
                != BotMessenger.EditOutcome.UPDATED) {
            int replacement = messenger.sendAiStatusGetId(owner, waiting, keyboard);
            if (replacement > 0) {
                retireStatusCard(owner, flow.screenId);
                if (!quota.bindScreen(owner, id, replacement)) {
                    retireStatusCard(owner, replacement);
                }
            }
        }
    }

    private boolean recapWorkersFull() {
        return managedRequests.getActiveCount() + managedRequests.getQueue().size() >= managedRequests.getMaximumPoolSize();
    }

    // One Java bot per SQLite file. Limit admission to the available worker slots.
    // An interrupted upstream request has an unknown outcome and must never be replayed automatically.
    @Scheduled(fixedDelay = 1000)
    void pumpRecaps() {
        if (!managed() || managedRequests.isShutdown() || recapWorkersFull()) return;
        for (var candidate : quota.pending()) {
            if (recapWorkersFull()) return;
            long owner = candidate.owner();
            if (jobs.containsKey(owner)) continue;
            // Do not block the scheduler or other owners on a slow Telegram conversation.
            OwnerLock lock = acquireReference(owner);
            if (!lock.tryLock()) {
                releaseReference(owner);
                continue;
            }
            try {
                if (jobs.containsKey(owner)) continue;
                var entry = quota.current(candidate).orElse(null);
                if (entry == null) continue;
                if ("running".equals(entry.stage())) {
                    quota.release(entry);
                    if (entry.schedule() != null && silentRun(owner, entry.export())) {
                        scheduledResults.failedByExport(owner, entry.export(), "analysis_timeout");
                        continue;
                    }
                    screen(owner, entry.screen(), label(owner, "analysis_timeout"),
                            List.of(row(label(owner, "return_export"), "ai:export:" + entry.export())));
                    continue;
                }
                var saved = vault.recovery(owner, entry.id());
                var pass = queuedPass(entry);
                if (saved.isEmpty() || pass.isEmpty()) {
                    if (quota.cancel(owner, entry.id())) {
                        if (entry.schedule() != null && silentRun(owner, entry.export())) {
                            boolean depleted = saved.isPresent() && RecapPasses.GOD.equals(entry.order())
                                    && access(owner).filter(this::emptyBalance).isPresent();
                            scheduledResults.failedByExport(owner, entry.export(), depleted ? "tokens_exhausted" : "expired");
                        } else screen(owner, entry.screen(), label(owner, "expired"),
                                saved.isPresent() && RecapPasses.GOD.equals(entry.order())
                                        ? List.of(row(label(owner, "return_export"), "ai:export:" + entry.export()))
                                        : List.of());
                    }
                    continue;
                }
                if (pacing != null && !pacing.admit(now.get().toEpochMilli())) return;
                var flow = new Flow(Step.RECAP_CHOICE, now.get());
                flow.queued = entry;
                flow.schedule = entry.schedule();
                flow.screenId = entry.screen();
                flow.exportId = entry.export();
                flow.provider = "managed";
                flow.credential = new AiVault.Credential(flow.provider, pass.get().id(), true);
                flow.model = saved.get().model();
                flow.instruction = saved.get().instruction();
                flow.access = pass.get();
                flow.question = entry.question();
                flow.newQuestion = entry.followup();
                flow.bonus = entry.bonus();
                flow.ceiling = entry.ceiling();
                dispatch(owner, flow, BotWorkAdmission.IMMEDIATE);
            } catch (AiVault.Unavailable invalid) {
                quota.release(candidate);
                if (candidate.schedule() != null && silentRun(owner, candidate.export())) {
                    scheduledResults.failedByExport(owner, candidate.export(), "expired");
                } else say(owner, "expired");
            } catch (RuntimeException failure) {
                // No replay of running work: the next pass reconciles its hold first.
                LOG.warn("Recap queue item could not be dispatched: {}", failure.getClass().getSimpleName());
            } finally {
                unlockOwner(owner, lock);
            }
        }
    }

    private java.util.Optional<RecapPasses.Pass> queuedPass(RecapQuota.Entry entry) {
        long owner = entry.owner();
        var active = passes.active(owner);
        if (active.filter(p -> RecapPasses.GOD.equals(p.id())).isPresent()) return active;
        if (RecapPasses.FREE.equals(entry.order())) return java.util.Optional.of(quota.free(owner));
        if (RecapPasses.GOD.equals(entry.order())) {
            var free = quota.free(owner);
            boolean included = entry.question() ? quota.freeEnabled() && quota.bonus(owner, entry.export())
                    : free.remaining() > 0;
            return included ? java.util.Optional.of(free) : java.util.Optional.empty();
        }
        return active.filter(p -> p.id().equals(entry.order()) || !p.buckets().isEmpty()
                && !quota.legacy(new RecapPasses.Pass(entry.order(), 0, 0, 0)));
    }

    private void restoreRecap(long owner, int screenId, ResultCard card) {
        // Limit screens use short-lived actions. Rebuild them with the current balance and key.
        var actions = card.rows().stream().flatMap(List::stream)
                .map(InlineKeyboardButton::getCallbackData).filter(java.util.Objects::nonNull).toList();
        if (actions.stream().anyMatch(a -> a.startsWith("ai:pickrecap:"))) {
            var export = actions.stream().filter(a -> a.startsWith("ai:export:")).findFirst().orElseThrow();
            openExport(owner, validatedId(export.substring("ai:export:".length())), screenId);
        } else {
            screen(owner, screenId, card.text(), card.rows());
        }
    }

    private void showPass(long owner, int screenId, InlineKeyboardMarkup previous) {
        if (passes == null || !passes.enabled()) {
            say(owner, "off");
            return;
        }
        if (stars != null) stars.visit(owner, screenId, "ai:pass");
        var active = passes.activeLegacy(owner);
        List<InlineKeyboardRow> rows = new ArrayList<>();
        String text;
        if (managed() || passes.god(owner)) {
            var selected = access(owner).orElseThrow();
            text = profile(owner, selected);
            if (managed() && RecapPasses.FREE.equals(selected.id())) {
                var paid = passes.active(owner);
                if (paid.isPresent()) text += "\n\n" + profile(owner, paid.get());
            }
        } else if (active.isPresent()) {
            var pass = active.get();
            var until = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .withZone(java.time.ZoneOffset.UTC).format(Instant.ofEpochSecond(pass.expires()));
            text = label(owner, "pass_active", until, pass.remaining(), "/paysupport")
                    + passes.queuedUntil(owner).map(end -> "\n" + label(owner, "pass_queued", end)).orElse("");
        } else if (!passes.salesOpen()) {
            text = label(owner, "unavailable") + "\n" + label(owner, "pass_support", "/paysupport", "/terms");
        } else {
            text = label(owner, "pass_offer", passes.price, passes.quota, passes.kb, passes.providerNames(),
                    "/terms", "/paysupport");
            rows.add(row(label(owner, "pass_accept", passes.price), "ai:buy:" + RecapPasses.offerToken(owner, passes)));
        }
        if (!managed() && active.isEmpty()) {
            rows.add(BotStars.helpRow(label(owner, "terms_button"), label(owner, "support_button")));
        }
        // The invoice may outlive the session. Rebuild only navigation whose handlers check ownership.
        if (!managed() && previous != null && previous.getKeyboard() != null) {
            var actions = previous.getKeyboard().stream().flatMap(List::stream)
                    .map(InlineKeyboardButton::getCallbackData).filter(java.util.Objects::nonNull).toList();
            // If an answer already exists, keep redelivery prominent and
            // never turn a delivery problem into a second generation.
            if (!restoreAction(owner, rows, actions, "redeliver", "redeliver")) {
                restoreAction(owner, rows, actions, "retry", "regenerate");
                restoreAction(owner, rows, actions, "otherkey", "other_connection");
                restoreAction(owner, rows, actions, "smaller", "shorter_period");
                restoreAction(owner, rows, actions, "another", "another_question");
            }
            restoreAction(owner, rows, actions, "export", "return_export");
        }
        String back = stars == null ? null : stars.backAction(owner, screenId, null);
        rows.add(row(backLabel(owner), back != null ? back : ExportBot.CB_SETTINGS_OPEN));
        screen(owner, screenId, text, rows);
    }

    private boolean restoreAction(long owner, List<InlineKeyboardRow> rows, List<String> actions,
                                  String action, String caption) {
        var match = actions.stream().filter(data -> data.matches("ai:" + action + ":" + ID_PATTERN)).findFirst();
        match.ifPresent(data -> rows.add(row(label(owner, caption), data)));
        return match.isPresent();
    }

    private static boolean subscribed(RecapPasses.Pass pass) {
        return !pass.buckets().isEmpty() && !pass.id().startsWith("grant:");
    }

    private void offerPlans(long owner, List<InlineKeyboardRow> rows, boolean paid, String suffix) {
        if (!paid) rows.add(row(label(owner, "tariffs"), "ai:plans" + suffix));
        else if (stars != null && stars.hasUpgrade(owner)) {
            rows.add(row(label(owner, "upgrade_button"), "ai:upgrades" + suffix));
        }
    }

    private void useAccess(long owner, Flow flow, RecapPasses.Pass pass, int size) {
        flow.access = pass;
        flow.provider = "managed";
        flow.credential = new AiVault.Credential(flow.provider, pass.id(), true);
        flow.model = new AiProviders.Model("managed", pass.maxBytes(), null, null);
        if (size > pass.maxBytes() || (pass.remaining() <= 0 && !included(owner, flow))) {
            var rows = new ArrayList<InlineKeyboardRow>();
            boolean free = managed() && RecapPasses.FREE.equals(pass.id());
            boolean salesOpen = managed() && passes.recurringSalesOpen();
            boolean paid = managed() && subscribed(pass) && pass.remaining() <= 0 && size <= pass.maxBytes();
            if (salesOpen) offerPlans(owner, rows, paid, "");
            else if (!managed() && pass.expires() == 0) rows.add(row(label(owner, "pass_title"), "ai:pass"));
            else if (managed()) rows.add(row(label(owner, "profile"), "ai:pass"));
            rows.add(row(label(owner, "other_connection"), action(flow, "pickrecap", "")));
            rows.add(row(label(owner, "return_export"), "ai:export:" + flow.exportId));
            rows.add(row(i18n.msg(language(owner), "bot.button.main_menu"), BotKeyboards.SETTINGS_BACK));
            String limit = label(owner, !managed() && pass.expires() == 0 ? "pass_tomorrow" : "pass_limit");
            if (free && pass.remaining() <= 0) {
                limit = freeLimit(owner, pass, salesOpen);
            } else if (paid) {
                limit = label(owner, "paid_exhausted");
            }
            screen(owner, flow.screenId, size > pass.maxBytes() ? label(owner, "pass_large", pass.maxBytes()/1024)
                    : limit, rows);
            return;
        }
        if (managed() && flow.newQuestion) askRecapInstruction(owner, flow);
        else showRecapChoice(owner, flow);
    }

    private void openExport(long owner, String exportId) {
        openExport(owner, exportId, 0);
    }

    private boolean offerPendingDelivery(long owner, String exportId, int screenId) {
        var pending = vault.pendingDelivery(owner, exportId);
        if (pending.isEmpty()) return false;
        if (scheduledResults != null && scheduledResults.ownsPendingDelivery(owner, exportId, pending.get())) {
            say(owner, "busy");
            return true;
        }
        if (jobs.containsKey(owner) || vault.hasReceipt(owner, pending.get())) {
            say(owner, "busy");
            return true;
        }
        clear(owner);
        screen(owner, screenId, label(owner, "delivery_failed"), List.of(
                row(label(owner, "redeliver"), "ai:redeliver:" + pending.get()),
                row(i18n.msg(language(owner), "bot.button.main_menu"), BotKeyboards.SETTINGS_BACK)));
        return true;
    }

    private void openExport(long owner, String exportId, int screenId) {
        if (offerPendingDelivery(owner, exportId, screenId)) return;
        var active = activeProfile(owner);
        byte[] content = vault.export(owner, exportId);
        Arrays.fill(content, (byte) 0);
        Flow flow = new Flow(Step.RECAP_CHOICE, now.get());
        flow.exportId = exportId;
        flow.screenId = screenId;
        if (exportSources != null) {
            exportSources.lookup(owner, exportId).map(AiShorterExportService.Metadata::recoveryId)
                    .flatMap(id -> vault.shorterQuestion(owner, id)).ifPresent(question -> flow.instruction = question);
        }
        replace(owner, flow);
        var access = access(owner);
        if (access.isPresent() && (active.isEmpty() || (!managed() && access.get().expires() > 0))) {
            useAccess(owner, flow, access.get(), content.length);
            return;
        }
        if (active.isEmpty()) {
            pickRecapProfile(owner, flow);
            return;
        }
        useProfile(flow, active.get());
        showRecapChoice(owner, flow);
    }

    private void askRecapInstruction(long owner, Flow flow) {
        flow.replyPromptId = messenger.askSensitiveReply(owner, label(owner, flow.newQuestion ? "reply_question" : "reply_instruction"));
        if (flow.replyPromptId <= 0) {
            say(owner, "unavailable");
            return;
        }
        flow.question = true;
        flow.step = Step.INSTRUCTION;
    }

    private static final Map<String, Step> ACTION_STAGES = Map.ofEntries(
            Map.entry("effort", Step.EFFORT), Map.entry("effortback", Step.EFFORT),
            Map.entry("charge", Step.RECAP_CHOICE), Map.entry("service", Step.RECAP_CHOICE),
            Map.entry("delete", Step.REMOVE), Map.entry("extended", Step.PROBE),
            Map.entry("issuer", Step.PROVIDER), Map.entry("page", Step.MODEL), Map.entry("model", Step.MODEL),
            Map.entry("backmodels", Step.PROBE), Map.entry("summary", Step.RECAP_CHOICE),
            Map.entry("custom", Step.RECAP_CHOICE), Map.entry("pickrecap", Step.RECAP_CHOICE),
            Map.entry("pickprofile", Step.RECAP_PROFILE), Map.entry("resume", Step.RECAP_CHOICE),
            Map.entry("probe", Step.PROBE), Map.entry("oncemodels", Step.RECAP_CHOICE),
            Map.entry("oncepage", Step.RECAP_MODEL), Map.entry("oncemodel", Step.RECAP_MODEL),
            Map.entry("recapback", Step.RECAP_MODEL), Map.entry("profileback", Step.RECAP_PROFILE),
            Map.entry("retrymodels", Step.CATALOG_RETRY), Map.entry("retryprobe", Step.PROBE));
    private static final int MODEL_PAGE_SIZE = 8;
    private static final java.util.Set<String> RECAP_SCREEN_ACTIONS = java.util.Set.of(
            "summary", "custom", "resume", "pickrecap", "pickprofile", "oncemodels", "oncepage", "oncemodel", "recapback", "profileback");

    private void handleAction(long owner, Flow flow, String action, String argument, BotWorkAdmission admission) {
        if (flow.step == Step.SEARCH && "backsearch".equals(action)) {
            finishSearch(owner, flow, null);
            return;
        }
        if (flow.step == Step.MODEL || flow.step == Step.RECAP_MODEL) {
            switch (action) {
                case "position" -> { return; }
                case "current" -> {
                    int index = java.util.stream.IntStream.range(0, flow.availableModels.size())
                            .filter(i -> flow.availableModels.get(i).id().equals(flow.currentModel))
                            .findFirst().orElse(-1);
                    if (index < 0) {
                        say(owner, "error_model");
                    } else {
                        flow.freeOnly = false;
                        flow.modelQuery = "";
                        showCatalogPage(owner, flow, index / MODEL_PAGE_SIZE);
                    }
                    return;
                }
                case "search" -> {
                    flow.replyPromptId = messenger.askSensitiveReply(owner, label(owner, "search_prompt"));
                    if (flow.replyPromptId <= 0) {
                        say(owner, "unavailable");
                        return;
                    }
                    flow.step = Step.SEARCH;
                    screen(owner, flow.screenId, label(owner, "search_prompt"),
                            List.of(row(backLabel(owner), action(flow, "backsearch", ""))));
                    return;
                }
                case "free", "all", "resetsearch" -> {
                    if ("resetsearch".equals(action)) {
                        flow.modelQuery = "";
                    } else {
                        flow.freeOnly = "free".equals(action);
                    }
                    showCatalogPage(owner, flow, 0);
                    return;
                }
            }
        }
        if (flow.step != ACTION_STAGES.get(action)) {
            say(owner, "expired");
            return;
        }
        switch (action) {
            case "issuer" -> beginKey(owner, flow, argument);
            case "page" -> showModels(owner, flow, Integer.parseInt(argument));
            case "model", "oncemodel" -> chooseModel(owner, flow, flow.availableModels.get(Integer.parseInt(argument)));
            case "effortback" -> showCatalogPage(owner, flow, flow.modelPage);
            case "effort" -> {
                if (!AiProviders.efforts(flow.candidate.id()).contains(argument)) {
                    say(owner, "expired");
                    return;
                }
                finishModel(owner, flow, flow.candidate.withEffort(argument));
            }
            case "backmodels" -> showModels(owner, flow, flow.modelPage);
            case "summary" -> startRecap(owner, flow, AiAnalysis.briefInstruction(
                    language(owner).getLocale().getDisplayLanguage(java.util.Locale.ENGLISH)), admission);
            case "custom" -> askRecapInstruction(owner, flow);
            case "charge" -> {
                if (flow.ceiling > 0) queue(owner, flow, admission);
                else say(owner, "expired");
            }
            case "service" -> {
                byte[] bytes = vault.export(owner, flow.exportId);
                Arrays.fill(bytes, (byte) 0);
                useAccess(owner, flow, access(owner).orElseThrow(), bytes.length);
            }
            case "pickrecap" -> pickRecapProfile(owner, flow);
            case "pickprofile" -> {
                var choice = flow.choices.get(Integer.parseInt(argument));
                useProfile(flow, choice);
                if (flow.newQuestion) {
                    askRecapInstruction(owner, flow);
                } else {
                    showRecapChoice(owner, flow);
                }
            }
            case "resume" -> startRecap(owner, flow, flow.instruction, admission);
            case "oncemodels" -> {
                if (flow.choiceParent == Step.RECAP_MODEL) showOneOffModels(owner, flow, flow.modelPage);
                else loadOneOffModels(owner, flow);
            }
            case "oncepage" -> showOneOffModels(owner, flow, Integer.parseInt(argument));
            case "recapback", "profileback" -> {
                if (flow.recapParent != null) {
                    clear(owner);
                    restoreRecap(owner, flow.screenId, flow.recapParent);
                } else if (flow.access != null || flow.credential == null) {
                    openExport(owner, flow.exportId, flow.screenId);
                } else {
                    showRecapChoice(owner, flow);
                }
            }
            case "delete" -> removeKey(owner, flow.provider, flow.expectedRevision, flow.screenId);
            case "retrymodels" -> retryModels(owner, flow);
            case "probe", "retryprobe", "extended" -> {
                if (action.equals(flow.probeAction) && Integer.toString(flow.probeRevision).equals(argument)) {
                    flow.extendedProbe |= "extended".equals(action);
                    dispatchProbe(owner, flow);
                } else {
                    say(owner, "expired");
                }
            }
            default -> throw new AiVault.Unavailable();
        }
    }

    private void showRecapChoice(long owner, Flow flow) {
        showRecapChoice(owner, flow, null);
    }

    private void showRecapChoice(long owner, Flow flow, String notice) {
        // A previous summary button must never authorize a different key or model.
        flow.nonce = UUID.randomUUID().toString();
        flow.step = Step.RECAP_CHOICE;
        List<InlineKeyboardRow> rows = new ArrayList<>();
        if (flow.instruction == null) {
            flow.question = false;
            rows.add(row(label(owner, "summary"), action(flow, "summary", "")));
        } else {
            rows.add(row(label(owner, "regenerate"), action(flow, "resume", "")));
            rows.add(row(label(owner, "another_question"), action(flow, "custom", "")));
        }
        flow.acceptsInstruction = flow.instruction == null;
        if (flow.recapParent != null) {
            String back = flow.choiceParent == Step.RECAP_MODEL ? "oncemodels" : "pickrecap";
            rows.add(row(backLabel(owner), action(flow, back, "")));
        } else if (flow.access == null && flow.recoveryId != null && !flow.newQuestion) {
            rows.add(row("🤖 " + label(owner, "models"), action(flow, "oncemodels", "")));
            rows.add(row(label(owner, "other_connection"), action(flow, "pickrecap", "")));
        }
        rows.add(row(i18n.msg(language(owner), "bot.button.main_menu"), BotKeyboards.SETTINGS_BACK));
        String text = recapDisclosure(owner, flow);
        if (notice != null) {
            text = label(owner, notice) + "\n\n" + text;
        }
        if (flow.screenId == 0 && flow.acceptsInstruction) {
            Integer id = messenger.sendWithKeyboard(owner, text, InlineKeyboardMarkup.builder().keyboard(rows).build());
            if (id != null && id > 0) flow.screenId = id;
        } else {
            screen(owner, flow.screenId, text, rows);
        }
    }

    private void loadOneOffModels(long owner, Flow flow) {
        if (!matchesActiveProfile(owner, flow)) {
            say(owner, "expired");
            return;
        }
        flow.step = Step.VERIFY;
        try {
            keyChecks.execute(() -> {
                OwnerLock startLock = lockOwner(owner);
                try {
                    if (!isCurrent(owner, flow)) {
                        return;
                    }
                } finally {
                    unlockOwner(owner, startLock);
                }
                AiProviders.CatalogResult catalog = null;
                String error = "no_models";
                try {
                    byte[] key = vault.openKey(owner, flow.credential);
                    try {
                        var adapter = providers.get(flow.provider);
                        if (validationAdmission == null) {
                            catalog = adapter.listTextCatalog(key);
                        } else {
                            var decision = validationAdmission.acquire(owner, flow.provider);
                            if (decision.admitted()) {
                                try (var lease = decision.lease()) {
                                    catalog = adapter.listTextCatalog(key);
                                }
                            } else {
                                error = "busy";
                            }
                        }
                    } finally {
                        Arrays.fill(key, (byte) 0);
                    }
                } catch (AiProviders.Failure ex) {
                    LOG.info("One-off catalog failed provider={} error={} status={} diagnostic={}",
                            flow.provider, ex.error(), ex.providerStatus(), ex.diagnosticCode());
                    error = ex.error() == AiProviders.Error.CATALOG_FORBIDDEN ? "catalog_forbidden"
                            : "error_" + ex.error().name().toLowerCase(java.util.Locale.ROOT);
                } catch (RuntimeException ex) {
                    error = "unavailable";
                }
                OwnerLock lock = lockOwner(owner);
                try {
                    if (isCurrent(owner, flow)) {
                        if (catalog != null && catalog.state() == AiProviders.CatalogState.FORBIDDEN) {
                            showRecapChoice(owner, flow, "catalog_forbidden");
                        } else if (catalog == null || catalog.models().isEmpty()) {
                            showRecapChoice(owner, flow, error);
                        } else {
                            flow.availableModels = catalog.models();
                            flow.currentModel = flow.model.id();
                            showOneOffModels(owner, flow, flow.modelPage);
                        }
                    }
                } finally {
                    unlockOwner(owner, lock);
                }
            });
            if (flow.screenId > 0) {
                screen(owner, flow.screenId, label(owner, "checking"), List.of());
            } else {
                say(owner, "checking");
            }
        } catch (RejectedExecutionException ex) {
            showRecapChoice(owner, flow, "busy");
        }
    }

    private void showOneOffModels(long owner, Flow flow, int page) {
        flow.step = Step.RECAP_MODEL;
        flow.choiceParent = Step.RECAP_MODEL;
        showModelPage(owner, flow, page, "oncemodel", "oncepage");
    }

    private void showModels(long owner, Flow flow, int page) {
        flow.step = Step.MODEL;
        showModelPage(owner, flow, page, "model", "page");
    }

    private void finishSearch(long owner, Flow flow, String text) {
        if (flow.replyPromptId > 0) {
            messenger.deleteSensitiveMessage(owner, flow.replyPromptId);
            flow.replyPromptId = 0;
        }
        if (text != null) {
            flow.modelQuery = text.toLowerCase(java.util.Locale.ROOT);
        }
        showCatalogPage(owner, flow, text == null ? flow.modelPage : 0);
    }

    private void showCatalogPage(long owner, Flow flow, int page) {
        if (flow.exportId == null) {
            showModels(owner, flow, page);
        } else {
            showOneOffModels(owner, flow, page);
        }
    }

    private static boolean hasPrice(AiProviders.Model model) {
        return model.inputPrice() != null && model.outputPrice() != null;
    }

    private static boolean freeModel(AiProviders.Model model) {
        return hasPrice(model) && model.inputPrice().signum() == 0 && model.outputPrice().signum() == 0;
    }

    private void showModelPage(long owner, Flow flow, int page, String selectAction, String pageAction) {
        var models = flow.availableModels;
        // Buttons always reference the original catalog. Filtering must never change their meaning.
        List<Integer> indices = java.util.stream.IntStream.range(0, models.size())
                .filter(i -> !flow.freeOnly || freeModel(models.get(i)))
                .filter(i -> models.get(i).id().toLowerCase(java.util.Locale.ROOT).contains(flow.modelQuery))
                .boxed().toList();
        int pages = Math.max(1, (indices.size() + MODEL_PAGE_SIZE - 1) / MODEL_PAGE_SIZE);
        if (page < 0 || page >= pages) {
            if (page != flow.modelPage) {
                say(owner, "expired");
                return;
            }
            // The upstream catalog can shrink while the user is reviewing the selection.
            page = pages - 1;
        }
        flow.modelPage = page;
        List<InlineKeyboardRow> rows = new ArrayList<>();
        for (int i = page * MODEL_PAGE_SIZE; i < Math.min(indices.size(), (page + 1) * MODEL_PAGE_SIZE); i++) {
            int index = indices.get(i);
            var model = models.get(index);
            String prefix = model.id().equals(flow.currentModel) ? "✓ " : "";
            rows.add(row(telegramButtonLabel(prefix + model.id()), action(flow, selectAction, Integer.toString(index))));
        }
        InlineKeyboardRow nav = new InlineKeyboardRow();
        if (page > 0) {
            nav.add(button("‹ " + label(owner, "previous"), action(flow, pageAction, Integer.toString(page - 1))));
        }
        nav.add(button((page + 1) + " / " + pages, action(flow, "position", "")));
        if (page + 1 < pages) {
            nav.add(button(label(owner, "next") + " ›", action(flow, pageAction, Integer.toString(page + 1))));
        }
        rows.add(nav);
        if (flow.currentModel != null) {
            rows.add(row(telegramButtonLabel("✓ " + flow.currentModel), action(flow, "current", "")));
        }
        var filters = new InlineKeyboardRow(button(label(owner, "search"), action(flow, "search", "")));
        if (flow.freeOnly || models.stream().anyMatch(BotAiFlow::hasPrice)) {
            String mode = flow.freeOnly ? "all" : "free";
            filters.add(button(label(owner, mode), action(flow, mode, "")));
        }
        rows.add(filters);
        if (!flow.modelQuery.isEmpty()) {
            rows.add(row(label(owner, "reset_search"), action(flow, "resetsearch", "")));
        }
        if (flow.exportId == null) {
            rows.add(row(label(owner, "cancel_action"), "ai:cancelkey:" + flow.nonce));
        } else {
            rows.add(row(backLabel(owner), action(flow, "recapback", "")));
        }
        screen(owner, flow.screenId, label(owner, indices.isEmpty() ? "no_matches" : "models"), rows);
    }

    private String recapDisclosure(long owner, Flow flow) {
        if (flow.access != null) {
            var pass = flow.access;
            if (managed()) return label(owner, flow.instruction == null ? "brief_help" : "recap_followup");
            String disclosure = RecapPasses.GOD.equals(pass.id()) ? "∞" : pass.expires() == 0
                    ? label(owner, "pass_free", pass.remaining(), pass.maxBytes()/1024, passes.disclosure(pass.id()))
                    : label(owner, "pass_route", pass.remaining(), passes.providerNames());
            return flow.instruction == null ? label(owner, "brief_help") + "\n" + disclosure : disclosure;
        }
        if (flow.recoveryId == null) {
            return label(owner, "brief_help") + "\n" + label(owner, "recap_mode", providers.get(flow.provider).label());
        }
        String pricing = flow.model.inputPrice() == null || flow.model.outputPrice() == null
                ? label(owner, "unknown_price")
                : label(owner, "probe_rates", flow.model.inputPrice().toPlainString(),
                        flow.model.outputPrice().toPlainString());
        return label(owner, "instruction", providers.get(flow.provider).label(), flow.model.displayName())
                + "\n" + pricing;
    }

    private void useProfile(Flow flow, AiVault.Profile profile) {
        flow.access = null;
        if (!profile.credential().equals(flow.credential)) {
            flow.freeOnly = false;
            flow.modelQuery = "";
            flow.modelPage = 0;
        }
        flow.credential = profile.credential();
        flow.provider = profile.credential().provider();
        flow.model = providers.recapModel(profile);
    }

    private List<AiVault.Profile> availableProfiles(long owner) {
        return vault.profiles(owner).stream()
                .filter(p -> AiProviders.supportsRecap(p.credential().provider())).toList();
    }

    private void pickRecapProfile(long owner, Flow flow) {
        pickRecapProfile(owner, flow, null);
    }

    private void pickRecapProfile(long owner, Flow flow, String notice) {
        flow.nonce = UUID.randomUUID().toString();
        flow.choices = availableProfiles(owner).stream()
                .filter(p -> !p.credential().equals(flow.failedKey)).toList();
        flow.step = Step.RECAP_PROFILE;
        flow.choiceParent = Step.RECAP_PROFILE;
        if (flow.choices.isEmpty() && flow.recapParent == null && (flow.access == null || !managed())) {
            List<InlineKeyboardRow> options = new ArrayList<>();
            if (passes != null && passes.enabled()) options.add(row(label(owner, "pass_title"), "ai:pass"));
            options.add(row(label(owner, "add"), "ai:add"));
            if (flow.newQuestion) options.add(row(label(owner, "another_question"), returnToExport(flow)));
            options.add(row(label(owner, "return_export"), "ai:export:" + flow.exportId));
            options.add(row(i18n.msg(language(owner), "bot.button.main_menu"), BotKeyboards.SETTINGS_BACK));
            screen(owner, flow.screenId, label(owner, "need_key"), options);
            return;
        }
        List<InlineKeyboardRow> rows = new ArrayList<>();
        var connections = vault.connections(owner);
        for (int i = 0; i < flow.choices.size(); i++) {
            var profile = flow.choices.get(i);
            String provider = providers.get(profile.credential().provider()).label();
            String title = connections.stream().filter(c -> c.credential().equals(profile.credential()))
                    .map(c -> keyLabel(c, provider)).findFirst().orElse(provider) + " · " + profile.displayName();
            rows.add(row(telegramButtonLabel(title), action(flow, "pickprofile", Integer.toString(i))));
        }
        rows.add(row(label(owner, "add"), "ai:add"));
        rows.add(row(backLabel(owner), action(flow, "profileback", "")));
        String title = label(owner, "other_connection");
        screen(owner, flow.screenId, notice == null ? title : label(owner, notice) + "\n\n" + title, rows);
    }

    private void recover(long owner, String rawId, String action, BotWorkAdmission admission, int screenId, Message message) {
        Job active = jobs.get(owner);
        if (active != null && (rawId.equals(active.redeliveryId) || "another".equals(action))) {
            say(owner, "busy");
            return;
        }
        var saved = vault.recovery(owner, validatedId(rawId));
        if (saved.isEmpty()) {
            say(owner, "expired");
            return;
        }
        var recovery = saved.get();
        Flow flow = new Flow(Step.RECAP_CHOICE, now.get());
        flow.exportId = recovery.exportId();
        flow.recoveryId = recovery.id();
        flow.screenId = screenId;
        if (screenId > 0 && message.getReplyMarkup() != null
                && ("otherkey".equals(action) || "recovermodel".equals(action))) {
            flow.recapParent = new ResultCard(message.getText(), message.getReplyMarkup().getKeyboard());
        }
        flow.instruction = recovery.instruction();
        flow.newQuestion = "another".equals(action);
        if (flow.newQuestion) {
            vault.preserveContinuation(owner, recovery.id());
            rememberLegacyAnswer(owner, flow.exportId, screenId);
            flow.screenId = 0;
        }
        if ("redeliver".equals(action)) {
            if (scheduledResults != null && scheduledResults.ownsPendingDelivery(owner, recovery.exportId(), recovery.id())) {
                say(owner, "expired");
                return;
            }
            flow.unsent = vault.unsentAnswer(owner, recovery.id()).orElse(null);
            if (flow.unsent == null) {
                say(owner, "expired");
                return;
            }
            // Delivery does not require the old provider credential to still be usable.
            flow.credential = new AiVault.Credential(recovery.provider(), recovery.revision(), false);
            flow.model = recovery.model();
            dispatch(owner, flow, admission);
            return;
        }
        if (offerPendingDelivery(owner, recovery.exportId(), flow.screenId)) return;
        if ("retry".equals(action) && !recovery.retryable()) {
            say(owner, "expired");
            return;
        }
        if ("managed".equals(recovery.provider()) && !"otherkey".equals(action)) {
            // Re-disclose current routing and limits. Never silently switch to a private key.
            if (flow.newQuestion) flow.instruction = null;
            replace(owner, flow);
            var current = flow.newQuestion && managed() && quota.freeEnabled() && quota.bonus(owner, flow.exportId)
                    && !passes.god(owner) ? java.util.Optional.of(quota.free(owner)) : access(owner);
            if (current.isEmpty()) {
                pickRecapProfile(owner, flow);
            } else {
                byte[] content = vault.export(owner, flow.exportId);
                Arrays.fill(content, (byte) 0);
                useAccess(owner, flow, current.get(), content.length);
            }
            return;
        }
        var previous = availableProfiles(owner).stream().filter(p ->
                p.credential().provider().equals(recovery.provider())
                    && p.credential().revision().equals(recovery.revision())).findFirst();
        if (previous.isPresent()) {
            useProfile(flow, previous.get());
            if (flow.recapParent != null && "otherkey".equals(action)) flow.failedKey = flow.credential;
            if (!flow.model.id().equals(recovery.model().id())
                    || !java.util.Objects.equals(flow.model.effort(), recovery.model().effort())) {
                flow.model = recovery.model();
            }
        }
        replace(owner, flow);
        if ("otherkey".equals(action) || previous.isEmpty()) {
            pickRecapProfile(owner, flow);
        } else if ("recovermodel".equals(action)) {
            loadOneOffModels(owner, flow);
        } else if ("another".equals(action)) {
            askRecapInstruction(owner, flow);
        } else {
            startRecap(owner, flow, flow.instruction, admission);
        }
    }

    private boolean matchesActiveProfile(long owner, Flow flow) {
        if (flow.access != null) {
            // The queued job's final authorization and any debit happen together in reserve().
            if (flow.queued != null && RecapPasses.GOD.equals(flow.access.id())) return true;
            if (RecapPasses.FREE.equals(flow.access.id()) && included(owner, flow)) return true;
            return (!managed() || RecapPasses.FREE.equals(flow.access.id()) ? access(owner) : passes.active(owner))
                    .filter(p -> p.remaining() > 0 && (p.id().equals(flow.access.id())
                            || (flow.queued != null && RecapPasses.GOD.equals(p.id()))
                            || (!flow.access.buckets().isEmpty() && !p.buckets().isEmpty()))).isPresent();
        }
        return availableProfiles(owner).stream().anyMatch(p -> p.credential().equals(flow.credential));
    }

    private void startRecap(long owner, Flow flow, String instruction, BotWorkAdmission admission) {
        if (offerPendingDelivery(owner, flow.exportId, flow.screenId)) return;
        if (!matchesActiveProfile(owner, flow)) {
            clear(owner);
            say(owner, "expired");
            return;
        }
        flow.instruction = instruction;
        if (managed() && flow.access != null) {
            flow.bonus = included(owner, flow) && flow.question;
            if (flow.newQuestion && !RecapPasses.GOD.equals(flow.access.id())) {
                estimateQuestion(owner, flow, admission);
                return;
            }
            boolean free = RecapPasses.FREE.equals(flow.access.id());
            flow.ceiling = free || quota.legacy(flow.access) ? 1 : Math.min(12, flow.access.remaining());
            if (!RecapPasses.GOD.equals(flow.access.id()) && !flow.bonus && (!free || flow.question)) {
                if (flow.replyPromptId > 0) {
                    messenger.deleteSensitiveMessage(owner, flow.replyPromptId);
                    flow.replyPromptId = 0;
                }
                flow.acceptsInstruction = false;
                flow.step = Step.RECAP_CHOICE;
                flow.nonce = UUID.randomUUID().toString();
                screen(owner, flow.screenId, label(owner, flow.ceiling == 1 ? "confirm_free" : "confirm_cost", flow.ceiling),
                        List.of(row(label(owner, "confirm_charge"), action(flow, "charge", "")),
                                row(label(owner, "return_export"), "ai:export:" + flow.exportId)));
                return;
            }
            queue(owner, flow, admission);
            return;
        }
        dispatch(owner, flow, admission);
    }

    private void estimateQuestion(long owner, Flow flow, BotWorkAdmission admission) {
        if (flow.bonus || RecapPasses.FREE.equals(flow.access.id()) || quota.legacy(flow.access)) {
            flow.ceiling = flow.bonus ? 0 : 1;
            queue(owner, flow, admission);
            return;
        }
        if (admission.start(() -> Boolean.TRUE) == null) return;
        flow.step = Step.LOADING;
        try {
            managedRequests.execute(() -> {
                try {
                    byte[] content = vault.export(owner, flow.exportId);
                    int cost;
                    try {
                        cost = RecapQuota.points(luna.count(flow.instruction,
                                new String(content, StandardCharsets.UTF_8)), 0);
                    } finally {
                        Arrays.fill(content, (byte) 0);
                    }
                    OwnerLock lock = lockOwner(owner);
                    try {
                        if (!isCurrent(owner, flow) || flow.step != Step.LOADING) return;
                        if (!matchesActiveProfile(owner, flow)) {
                            clear(owner);
                            say(owner, "expired");
                            return;
                        }
                        flow.ceiling = cost;
                        if (cost <= 1) {
                            queue(owner, flow, admission);
                        } else {
                            if (flow.replyPromptId > 0) {
                                messenger.deleteSensitiveMessage(owner, flow.replyPromptId);
                                flow.replyPromptId = 0;
                            }
                            flow.step = Step.RECAP_CHOICE;
                            flow.nonce = UUID.randomUUID().toString();
                            screen(owner, flow.screenId, label(owner, "confirm_cost", cost),
                                    List.of(row(label(owner, "confirm_charge"), action(flow, "charge", "")),
                                            row(label(owner, "return_export"), "ai:export:" + flow.exportId)));
                        }
                    } finally {
                        unlockOwner(owner, lock);
                    }
                } catch (RuntimeException failure) {
                    reportSnapshotFailure(owner, flow, "unavailable");
                }
            });
        } catch (RejectedExecutionException failure) {
            flow.step = Step.INSTRUCTION;
            say(owner, "busy");
        }
    }

    private void dispatch(long owner, Flow flow, BotWorkAdmission admission) {
        if (managed() && flow.queued == null && flow.unsent == null && quota.queued(owner)) {
            if (flow.schedule != null && silentRun(owner, flow.exportId)) throw new AiVault.Unavailable();
            say(owner, "busy");
            return;
        }
        Job job = new Job(now.get().plus(ANALYSIS_TIMEOUT), flow.unsent == null ? null : flow.recoveryId);
        job.silent = flow.schedule != null && silentRun(owner, flow.exportId);
        job.scheduledExport = job.silent ? flow.exportId : null;
        job.entry = flow.queued;
        job.task = new FutureTask<>(() -> analyze(owner, job, flow, admission), null);
        Boolean registered = admission.start(() -> jobs.putIfAbsent(owner, job) == null);
        if (registered == null) {
            return;
        }
        if (!registered) {
            if (flow.schedule != null && silentRun(owner, flow.exportId)) throw new AiVault.Unavailable();
            say(owner, "busy");
            return;
        }
        try {
            job.timeout = deadlines.schedule(() -> expireAnalysis(owner, job, flow),
                    ANALYSIS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            executor(job).execute(job.task);
            if (flow.queued == null && flow.schedule == null) clear(owner);
            if (job.cancelled.get()) {
                removeQueuedAnalysis(job);
            } else {
                if (flow.recoveryId != null && job.redeliveryId == null) {
                    vault.forgetRecap(owner, flow.recoveryId);
                }
                if (job.silent) return;
                String status = recapStatus(owner, job);
                job.lastStatus = status;
                var keyboard = recapStatusKeyboard(owner, job);
                job.statusMessageId = flow.screenId > 0 && messenger.tryEditMessageWithOutcome(
                        owner, flow.screenId, status, keyboard) == BotMessenger.EditOutcome.UPDATED
                        ? flow.screenId : messenger.sendAiStatusGetId(owner, status, keyboard);
                if (job.statusMessageId > 0 && job.statusMessageId != flow.screenId) {
                    if (job.entry != null) quota.bindScreen(owner, job.entry.id(), job.statusMessageId);
                    retireStatusCard(owner, flow.screenId);
                }
                requestRecapStatus(owner, job);
            }
        } catch (RejectedExecutionException ex) {
            stopTimeout(job);
            jobs.remove(owner, job);
            if (job.silent) {
                if (job.entry != null) quota.release(job.entry);
                scheduledFailure(owner, flow, "error_overload");
                return;
            }
            say(owner, "busy");
        }
    }

    private String recapStatus(long owner, Job job) {
        var stage = job.stage.get();
        if (stage.terminal && job.result != null) {
            return job.result.text();
        }
        return switch (stage) {
            case QUEUED -> {
                int position = 1;
                boolean waiting = false;
                for (Object queued : executor(job).getQueue().toArray()) {
                    if (queued == job.task) {
                        waiting = true;
                        break;
                    }
                    position++;
                }
                yield waiting ? label(owner, "recap_waiting_position", position) : label(owner, "queued");
            }
            case PREPARING -> label(owner, "recap_preparing");
            case PROVIDER -> label(owner, "recap_provider");
            case DELIVERING -> label(owner, "recap_delivering");
            case DONE -> label(owner, "recap_done");
            case FAILED -> label(owner, "recap_failed");
            case CANCELLED -> label(owner, "cancelled");
        };
    }

    private InlineKeyboardMarkup recapStatusKeyboard(long owner, Job job) {
        List<InlineKeyboardRow> rows;
        if (job.stage.get().terminal) {
            rows = job.result == null ? List.of() : job.result.rows();
        } else {
            rows = List.of(row(label(owner, "cancel_action"), "ai:cancelrecap:" + job.id));
        }
        return InlineKeyboardMarkup.builder().keyboard(rows).build();
    }

    private void advanceRecap(long owner, Job job, RecapStage next) {
        job.stage.getAndUpdate(previous -> previous.terminal ? previous : next);
        requestRecapStatus(owner, job);
    }

    private void requestRecapStatus(long owner, Job job) {
        synchronized (job) {
            if (job.silent || job.statusMessageId <= 0 || job.updatePending
                    || job.terminalRetryScheduled || job.terminalFallbackSent) return;
            job.updatePending = true;
        }
        // Separate from the bounded model worker and analysis deadline executors.
        try {
            recapNotices.execute(() -> {
                String status = null;
                try {
                    synchronized (job.statusLock) {
                        status = recapStatus(owner, job);
                        if (job.statusMessageId > 0 && !status.equals(job.lastStatus)
                                && messenger.tryEditMessage(owner, job.statusMessageId, status, recapStatusKeyboard(owner, job))) {
                            job.lastStatus = status;
                        }
                    }
                } finally {
                    finishRecapStatusAttempt(owner, job, status);
                }
            });
        } catch (RejectedExecutionException ex) {
            finishRecapStatusAttempt(owner, job, null);
        }
    }

    private void finishRecapStatusAttempt(long owner, Job job, String attempted) {
        synchronized (job) {
            job.updatePending = false;
            if (job.statusMessageId <= 0) return;
            String desired = recapStatus(owner, job);
            if (attempted != null && !attempted.equals(desired)) {
                // Catch up a stage that changed during the edit, including after job removal.
                requestRecapStatus(owner, job);
                return;
            }
            if (!job.stage.get().terminal || desired.equals(job.lastStatus) || deadlines.isShutdown()) return;
            if (!desired.equals(job.terminalRetryStatus)) {
                // A plain failure may be followed by an actionable recovery card.
                job.terminalRetryStatus = desired;
                job.terminalRetries = 0;
            }
            if (job.terminalRetries >= 3) {
                var result = job.result;
                if (result != null && !job.terminalFallbackSent) {
                    job.terminalFallbackSent = true;
                    notices.execute(() -> send(owner, result.text(), result.rows()));
                }
                return;
            }
            job.terminalRetryScheduled = true;
            try {
                deadlines.schedule(() -> {
                    synchronized (job) {
                        job.terminalRetryScheduled = false;
                        requestRecapStatus(owner, job);
                    }
                }, 1L << job.terminalRetries++, TimeUnit.SECONDS);
            } catch (RejectedExecutionException ex) {
                job.terminalRetryScheduled = false;
                LOG.debug("Recap status scheduler stopped");
            }
        }
    }

    @Scheduled(fixedDelay = 5_000)
    void refreshRecapPositions() {
        jobs.forEach(this::requestRecapStatus);
    }

    private void expireAnalysis(long owner, Job job, Flow flow) {
        synchronized (job) {
            if (job.stage.get().terminal) {
                return;
            }
            // Only the sender knows whether Telegram accepted the in-flight part.
            // Never interrupt it or wait for network I/O on the shared timer.
            if (job.stage.get() == RecapStage.DELIVERING) {
                job.deliveryExpired = true;
                return;
            }
            if (!jobs.remove(owner, job)) {
                return;
            }
            job.cancelled.set(true);
            job.stage.set(RecapStage.FAILED);
        }
        if (job.entry != null) quota.release(job.entry);
        if (ownerAlerts != null) ownerAlerts.failed(owner, job.redeliveryId == null
                ? OwnerAlerts.Fault.TIMEOUT : OwnerAlerts.Fault.DELIVERY);
        executor(job).remove(job.task);
        job.task.cancel(true);
        if (job.silent) {
            scheduledFailure(owner, flow, "analysis_timeout");
            return;
        }
        requestRecapStatus(owner, job);
        if (job.redeliveryId == null) {
            notices.execute(() -> sendRecovery(owner, job, flow, "analysis_timeout", true));
        } else {
            notices.execute(() -> send(owner, label(owner, "delivery_failed"),
                    List.of(row(label(owner, "redeliver"), "ai:redeliver:" + job.redeliveryId))));
        }
    }

    private void checkActive(Job job) {
        if (job.cancelled.get()) {
            throw new CancellationException();
        }
        if (job.deliveryExpired || !job.deadline.isAfter(now.get())) {
            throw new AnalysisDeadlineExceeded();
        }
    }

    private void checkSchedule(long owner, Job job, Flow flow) {
        if (flow.schedule != null && !schedules.current(owner, flow.schedule)) {
            advanceRecap(owner, job, RecapStage.CANCELLED);
            throw new CancellationException();
        }
    }

    private static <T> T measureGeneration(Supplier<T> generation) {
        long startedAt = System.nanoTime();
        boolean success = false;
        try {
            T result = generation.get();
            success = true;
            return result;
        } finally {
            LOG.info("Recap generation outcome={} elapsedMs={}", success ? "success" : "failure",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
        }
    }

    private void analyze(long owner, Job job, Flow flow, BotWorkAdmission admission) {
        long startedAt = System.nanoTime();
        int increasedCost = 0;
        try {
            checkActive(job);
            if (flow.unsent != null) {
                deliver(owner, job, flow, flow.unsent);
                return;
            }
            advanceRecap(owner, job, RecapStage.PREPARING);
            if (!matchesActiveProfile(owner, flow)) {
                reportJob(owner, job, scheduledBalanceEmpty(owner, job, flow) ? "tokens_exhausted" : "expired");
                return;
            }
            byte[] content = vault.export(owner, flow.exportId);
            byte[] key = null;
            try {
                if (content.length > RecapQuota.MAX_BYTES) {
                    reportRetry(owner, job, flow, "too_large");
                    return;
                }
                if (flow.access == null) key = vault.openKey(owner, flow.credential);
                if (admission.start(() -> {
                    synchronized (job) {
                        checkActive(job);
                        job.started = true;
                        return Boolean.TRUE;
                    }
                }) == null) {
                    throw new CancellationException();
                }
                // Consent may change while waiting for either executor or for the managed queue.
                checkSchedule(owner, job, flow);
                advanceRecap(owner, job, RecapStage.PROVIDER);
                String export = new String(content, StandardCharsets.UTF_8);
                String answer;
                if (flow.access == null) {
                    byte[] providerKey = key;
                    answer = measureGeneration(() -> providers.get(flow.provider)
                            .generateRecap(providerKey, flow.model, flow.instruction, export));
                } else if (flow.queued != null) {
                    var result = measureGeneration(() -> luna.generateService(flow.instruction, export, tokens -> {
                        checkActive(job);
                        // Token counting is a separate network request.
                        checkSchedule(owner, job, flow);
                        try {
                            String source = quota.reserve(flow.queued, tokens);
                            flow.credential = new AiVault.Credential(flow.provider, source, true);
                        } catch (RecapPasses.Exhausted exhausted) {
                            if (scheduledBalanceEmpty(owner, job, flow)) throw new ScheduledTokensExhausted();
                            throw exhausted;
                        }
                        if (pacing != null) pacing.account(now.get().toEpochMilli(), tokens, flow.instruction);
                        checkActive(job);
                    }));
                    checkActive(job);
                    String presented = AiAnalysis.presentAnswer(flow.instruction, result.answer());
                    synchronized (job) {
                        checkActive(job);
                        flow.checkpoint = quota.checkpoint(flow.queued, result.tokens(), result.cached(), result.output(),
                                () -> vault.rememberRecap(owner, flow.exportId, flow.credential,
                                        flow.instruction, false, flow.model, presented));
                        job.stage.set(RecapStage.DELIVERING);
                    }
                    deliver(owner, job, flow, presented);
                    return;
                } else if (RecapPasses.GOD.equals(flow.access.id())) {
                    answer = measureGeneration(() -> passes.generateGod(owner, flow.instruction, export, () -> checkActive(job)));
                } else if (flow.access.expires() == 0) {
                    answer = measureGeneration(() -> passes.generateFree(owner, flow.instruction, export, () -> checkActive(job)));
                } else {
                    answer = measureGeneration(() -> passes.generate(owner, flow.access.id(), flow.instruction, export, () -> checkActive(job)));
                }
                if (key != null && answer.contains(new String(key, StandardCharsets.US_ASCII))) {
                    reportJob(owner, job, "error_response");
                    return;
                }
                checkActive(job);
                deliver(owner, job, flow, AiAnalysis.presentAnswer(flow.instruction, answer));
            } finally {
                Arrays.fill(content, (byte) 0);
                if (key != null) {
                    Arrays.fill(key, (byte) 0);
                }
            }
        } catch (RecapQuota.QuoteIncreased increased) {
            increasedCost = increased.cost;
        } catch (ScheduledTokensExhausted exhausted) {
            reportJob(owner, job, "tokens_exhausted");
        } catch (RecapPasses.Exhausted exhausted) {
            reportRetry(owner, job, flow, "pass_limit");
        } catch (AnalysisDeadlineExceeded ex) {
            reportRetry(owner, job, flow, flow.unsent == null ? "analysis_timeout" : "delivery_failed");
        } catch (CancellationException ignored) {
            // The chat already received the cancellation result.
        } catch (AiProviders.Failure ex) {
            if (flow.queued != null && pacing != null) pacing.failed(now.get().toEpochMilli(), ex.error());
            LOG.info("Recap failed export={} provider={} model={} error={} status={} diagnostic={} elapsedMs={}",
                    flow.exportId, flow.provider, flow.model.id(), ex.error(), ex.providerStatus(), ex.diagnosticCode(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            if (flow.access != null && (ex.error() == AiProviders.Error.AUTH
                    || flow.queued != null && ex.error() == AiProviders.Error.QUOTA)) {
                reportRetry(owner, job, flow, "unavailable");
            } else if (ex.error() == AiProviders.Error.AUTH) {
                try {
                    vault.revokeVerification(owner, flow.credential);
                } finally {
                    reportRetry(owner, job, flow, "reconfigure");
                }
            } else {
                reportRetry(owner, job, flow, ex.error() == AiProviders.Error.CONTEXT ? "too_large"
                        : "error_" + ex.error().name().toLowerCase(java.util.Locale.ROOT));
            }
        } catch (RuntimeException ex) {
            job.failure = job.redeliveryId == null && flow.unsent == null && flow.checkpoint == null ? OwnerAlerts.Fault.GENERATION : OwnerAlerts.Fault.DELIVERY;
            reportJob(owner, job, "unavailable");
        } finally {
            if (flow.queued != null && flow.checkpoint == null) {
                try {
                    quota.release(flow.queued);
                } catch (org.springframework.dao.DataAccessException unavailable) {
                    job.scheduledFailure = null;
                    job.failure = OwnerAlerts.Fault.RESERVE;
                    LOG.warn("Recap hold will be recovered by the queue");
                }
            }
            if (job.failure != null && ownerAlerts != null && !job.cancelled.get()) {
                ownerAlerts.failed(owner, job.failure);
            }
            try {
                if (job.silent && job.scheduledFailure != null && !job.cancelled.get() && flow.checkpoint == null) {
                    scheduledFailure(owner, flow, job.scheduledFailure);
                }
            } finally {
                advanceRecap(owner, job, job.cancelled.get() ? RecapStage.CANCELLED : RecapStage.FAILED);
                stopTimeout(job);
                jobs.remove(owner, job);
            }
        }
        if (increasedCost > 0 && !job.cancelled.get()) {
            OwnerLock lock = lockOwner(owner);
            try {
                if (flows.containsKey(owner) || jobs.containsKey(owner)) return;
                Flow confirmation = new Flow(Step.RECAP_CHOICE, now.get());
                confirmation.access = flow.access;
                confirmation.exportId = flow.exportId;
                confirmation.instruction = flow.instruction;
                confirmation.credential = flow.credential;
                confirmation.provider = flow.provider;
                confirmation.model = flow.model;
                confirmation.question = true;
                confirmation.newQuestion = true;
                confirmation.ceiling = increasedCost;
                confirmation.screenId = job.statusMessageId;
                replace(owner, confirmation);
                screen(owner, confirmation.screenId, label(owner, "confirm_cost", increasedCost),
                        List.of(row(label(owner, "confirm_charge"), action(confirmation, "charge", "")),
                                row(label(owner, "return_export"), "ai:export:" + confirmation.exportId)));
            } finally {
                unlockOwner(owner, lock);
            }
        }
    }

    private void scheduledFailure(long owner, Flow flow, String reason) {
        if (ScheduledRecapErrors.retryable(reason)) {
            try {
                String recovery = vault.rememberRecap(owner, flow.exportId, flow.credential,
                        flow.instruction, true, flow.model, null);
                scheduledResults.retryByExport(owner, flow.exportId, recovery);
            } catch (AiVault.Unavailable unavailable) {
                LOG.debug("Scheduled export is no longer available for retry");
            }
        }
        scheduledResults.failedByExport(owner, flow.exportId, reason);
    }

    private void reportJob(long owner, Job job, String message) {
        if (job.silent) {
            job.scheduledFailure = message;
            return;
        }
        if (!job.stage.get().terminal && !job.cancelled.get() && jobs.remove(owner, job)) {
            say(owner, message);
        }
    }

    private void reportRetry(long owner, Job job, Flow failed, String message) {
        job.failure = switch (message) {
            case "analysis_timeout", "error_timeout" -> OwnerAlerts.Fault.TIMEOUT;
            case "error_overload" -> OwnerAlerts.Fault.OVERLOAD;
            case "error_network" -> OwnerAlerts.Fault.NETWORK;
            case "delivery_failed" -> OwnerAlerts.Fault.DELIVERY;
            case "error_response", "unavailable", "error_model" -> OwnerAlerts.Fault.GENERATION;
            default -> null;
        };
        if (job.silent) {
            job.scheduledFailure = message;
            return;
        }
        OwnerLock lock = lockOwner(owner);
        try {
            synchronized (job) {
                // A cancelled redelivery keeps its slot until the sender exits.
                if (job.cancelled.get() || !jobs.remove(owner, job)) {
                    return;
                }
            }
            sendRecovery(owner, job, failed, message, "error_network".equals(message)
                    || "error_response".equals(message) || "analysis_timeout".equals(message)
                    || "error_timeout".equals(message) || "error_overload".equals(message)
                    || "delivery_failed".equals(message) || "unavailable".equals(message));
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private void sendRecovery(long owner, Job job, Flow flow, String message, boolean retryable) {
        try {
            String id = vault.rememberRecap(owner, flow.exportId, flow.credential, flow.instruction, retryable,
                    flow.model, flow.unsent);
            List<InlineKeyboardRow> rows = new ArrayList<>();
            if (flow.unsent != null) {
                rows.add(row(label(owner, "redeliver"), "ai:redeliver:" + id));
            }
            if (retryable && flow.unsent == null) {
                rows.add(row(label(owner, "regenerate"), "ai:retry:" + id));
            }
            if ("managed".equals(flow.credential.provider())) {
                if (flow.unsent == null) rows.add(row(label(owner, "other_connection"), "ai:otherkey:" + id));
                rows.add(row(label(owner, managed() ? "profile" : "pass_title"), "ai:pass"));
            } else if (flow.unsent == null) {
                rows.add(row(label(owner, "other_connection"), "ai:otherkey:" + id));
                rows.add(row("🤖 " + label(owner, "models"), "ai:recovermodel:" + id));
            }
            rows.add(row(label(owner, "return_export"), "ai:export:" + flow.exportId));
            if (("too_large".equals(message) || "error_output_limit".equals(message))
                    && exportSources != null && exportSources.lookup(owner, flow.exportId)
                    .filter(source -> !periods(source).isEmpty()).isPresent()) {
                rows.add(row(label(owner, "shorter_period"), "ai:smaller:" + id));
            }
            if (job.statusMessageId > 0) {
                job.result = new ResultCard(label(owner, message), rows);
                if (job.stage.get().terminal) {
                    requestRecapStatus(owner, job);
                }
            } else {
                send(owner, label(owner, message), rows);
            }
        } catch (AiVault.Unavailable ex) {
            say(owner, message);
        }
    }

    private static final Map<String, Integer> DAYS = Map.of("24h", 1, "3d", 3, "7d", 7, "30d", 30);

    private Instant bound(String value, boolean end) {
        if (value == null) {
            return now.get();
        }
        if (value.length() == 10) {
            var day = java.time.LocalDate.parse(value).atStartOfDay();
            return (end ? day.plusDays(1).minusSeconds(1) : day).toInstant(java.time.ZoneOffset.UTC);
        }
        try {
            return java.time.OffsetDateTime.parse(value).toInstant();
        } catch (java.time.format.DateTimeParseException ex) {
            return java.time.LocalDateTime.parse(value).toInstant(java.time.ZoneOffset.UTC);
        }
    }

    private List<String> periods(AiShorterExportService.Metadata source) {
        try {
            List<String> choices = List.of("24h", "3d", "7d", "30d");
            if (source.periodPreset() == null && source.fromDate() == null) {
                return choices;
            }
            Duration sourceDuration = source.periodPreset() != null
                    ? Duration.ofDays(DAYS.getOrDefault(source.periodPreset(), 0))
                    : Duration.between(bound(source.fromDate(), false), bound(source.toDate(), true));
            return choices.stream().filter(p -> Duration.ofDays(DAYS.get(p)).compareTo(sourceDuration) < 0).toList();
        } catch (java.time.DateTimeException ex) {
            return List.of();
        }
    }

    private static String periodLabel(String period) {
        return switch (period) {
            case "24h" -> "bot.button.last_24h";
            case "3d" -> "bot.button.last_3d";
            case "7d" -> "bot.button.last_7d";
            case "30d" -> "bot.button.last_30d";
            default -> throw new AiVault.Unavailable();
        };
    }

    private void shorterLimit(long owner, int screenId) {
        BotLanguage lang = language(owner);
        var rows = new ArrayList<InlineKeyboardRow>();
        boolean recurring = passes != null && passes.recurringSalesOpen();
        if (recurring) rows.add(row(label(owner, "tariffs"), "ai:plans"));
        else if (passes != null && passes.salesOpen()) rows.add(row(label(owner, "pass_title"), "ai:pass"));
        else rows.add(row(label(owner, "support_button"), "billing:support"));
        rows.add(row(i18n.msg(lang, "bot.button.main_menu"), BotKeyboards.SETTINGS_BACK));
        screen(owner, screenId, i18n.msg(lang, recurring ? "bot.export.subscription_limit" : "bot.export.limit",
                ExportAccess.firstFreeDate().format(BotInputParser.dateFormat())), rows);
    }

    private void smaller(long owner, String id, String period, BotWorkAdmission admission, int screenId) {
        var recovery = vault.recovery(owner, id).orElseThrow(AiVault.Unavailable::new);
        var source = exportSources.lookup(owner, recovery.exportId()).orElseThrow(AiVault.Unavailable::new);
        var choices = periods(source);
        if (choices.isEmpty()) throw new AiVault.Unavailable();
        Instant end = bound(source.toDate(), true).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        boolean locked = exportJobs.historyLocked(owner);
        if (period == null) {
            screen(owner, screenId, label(owner, "shorter_period"), choices.stream().map(p -> {
                Instant from = shorterStart(end, p, locked);
                boolean restricted = locked && from.isBefore(ExportAccess.firstFreeDate()
                        .atStartOfDay().toInstant(java.time.ZoneOffset.UTC));
                String title = i18n.msg(language(owner), periodLabel(p));
                return row(restricted ? "🔒 " + title : title, "ai:smaller:" + id + ":" + p);
            }).toList());
        } else if (choices.contains(period)) {
            String from = queueDate(shorterStart(end, period, locked));
            if (exportJobs.requiresPremium(owner, from)) {
                shorterLimit(owner, screenId);
                return;
            }
            vault.pinQuestion(owner, id);
            String task;
            try {
                task = admission.start(() -> exportJobs.enqueueShorter(owner, owner,
                        new AiShorterExportService.Metadata(source.chatId(), source.topicId(), source.limit(), source.offsetId(),
                                period, from, queueDate(end), source.keywords(), source.excludeKeywords(),
                                source.preserveLinks(), id)));
            } catch (ExportAccess.PremiumRequired denied) {
                shorterLimit(owner, screenId);
                return;
            }
            if (task != null) {
                var keyboard = InlineKeyboardMarkup.builder()
                        .keyboardRow(row(i18n.msg(language(owner), "bot.button.cancel_export"),
                                ExportBot.CB_CANCEL_EXPORT + ":" + task)).build();
                int sent = screenId > 0 ? messenger.editMessage(owner, screenId, label(owner, "shorter_queued"), keyboard)
                        : messenger.sendWithKeyboardGetId(owner, label(owner, "shorter_queued"), keyboard);
                ExportBotCommandHandler.registerQueueCard(exportJobs, messenger, task, owner, sent);
            }
        }
    }

    private static Instant shorterStart(Instant end, String period, boolean locked) {
        if (locked && "7d".equals(period) && end.atOffset(java.time.ZoneOffset.UTC).toLocalDate()
                .equals(java.time.LocalDate.now(java.time.ZoneOffset.UTC))) {
            return ExportAccess.firstFreeDate().atStartOfDay().toInstant(java.time.ZoneOffset.UTC);
        }
        return end.minus(Duration.ofDays(DAYS.get(period)));
    }

    private static String queueDate(Instant instant) {
        return java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME
                .format(instant.atOffset(java.time.ZoneOffset.UTC));
    }

    private static void stopTimeout(Job job) {
        if (job.timeout != null) {
            job.timeout.cancel(false);
        }
    }

    private void deliver(long owner, Job job, Flow flow, String answer) {
        synchronized (job) {
            if (job.cancelled.get()) {
                return;
            }
            flow.unsent = answer;
            job.stage.set(RecapStage.DELIVERING);
        }
        // Persist the paid answer before the first Telegram send. A restart can
        // then resume via the original file, even if the status card was lost.
        String deliveryId = flow.checkpoint != null ? flow.checkpoint : job.redeliveryId;
        if (deliveryId == null) {
            try {
                deliveryId = vault.rememberRecap(owner, flow.exportId, flow.credential,
                        flow.instruction, false, flow.model, answer);
            } catch (AiVault.Unavailable | org.springframework.dao.DataAccessException unavailable) {
                // A just-expired snapshot or storage outage must not discard an
                // answer that can still be delivered to its owner immediately.
                LOG.warn("Recap delivery checkpoint unavailable");
            }
        }
        requestRecapStatus(owner, job);
        if (job.silent) {
            try {
                checkSchedule(owner, job, flow);
            } catch (CancellationException cancelled) {
                if (deliveryId != null) quota.discardScheduledDelivery(owner, flow.exportId, deliveryId);
                throw cancelled;
            }
            if (deliveryId == null || !scheduledResults.readyByExport(owner, flow.exportId, deliveryId)) {
                throw new AiVault.Unavailable();
            }
            job.stage.set(RecapStage.DONE);
            return;
        }
        // Dispatch publishes the progress card under the owner lock.
        OwnerLock lock = lockOwner(owner);
        unlockOwner(owner, lock);
        for (int from = 0; from < answer.length();) {
            synchronized (job) {
                checkActive(job);
            }
            int end = Math.min(from + 3500, answer.length());
            if (end < answer.length() && Character.isHighSurrogate(answer.charAt(end - 1))) {
                end--;
            }
            String part = answer.substring(from, end);
            boolean last = end == answer.length();
            var keyboard = last ? answerKeyboard(owner, flow, deliveryId) : null;
            var published = publishAnswerPart(owner, job, part, keyboard);
            int messageId = published.messageId();
            if (messageId == 0) {
                reportRetry(owner, job, flow, "delivery_failed");
                return;
            }
            from = end;
            flow.unsent = from == answer.length() ? null : answer.substring(from);
            boolean settled = true;
            AiVault.Receipt receipt = null;
            if (deliveryId != null) {
                receipt = new AiVault.Receipt(owner, deliveryId, answer.length() - from,
                        messageId, published.obsoleteStatusId());
                vault.saveReceipt(receipt);
                try {
                    settled = acknowledge(receipt, flow.exportId, flow.credential.provider(), flow.unsent);
                } catch (org.springframework.dao.DataAccessException unavailable) {
                    job.failure = OwnerAlerts.Fault.DELIVERY;
                    LOG.warn("Recap acknowledgement deferred");
                    return;
                }
            }
            if (!settled) {
                // Stop for a superseding answer. Expiry alone must not truncate
                // an in-flight send or cause an expired snapshot to be renewed.
                if (vault.pendingDelivery(owner, flow.exportId).isPresent()) {
                    return;
                }
                deliveryId = null;
            }
            if (last) {
                synchronized (job) {
                    stopTimeout(job);
                    job.stage.set(RecapStage.DONE);
                }
                moveAnswerKeyboard(owner, flow.exportId, messageId);
            }
            retireStatusCard(owner, published.obsoleteStatusId());
            if (receipt != null) vault.clearReceipt(receipt);
            if (last && flow.queued != null && !flow.newQuestion) {
                access(owner).filter(pass -> !RecapPasses.GOD.equals(pass.id())).ifPresent(pass -> {
                    var rows = new ArrayList<>(keyboard.getKeyboard());
                    if (pass.remaining() == 0 && passes.recurringSalesOpen()) {
                        offerPlans(owner, rows, subscribed(pass), ":answer");
                    }
                    messenger.tryEditSensitiveText(owner, messageId,
                            part + "\n" + balance(owner, pass.remaining()), markup(rows));
                });
            }
        }
    }

    private boolean acknowledge(AiVault.Receipt receipt, String export, String provider, String remaining) {
        if (remaining == null && quota != null && "managed".equals(provider)) {
            return quota.delivered(receipt.owner(), export, receipt.id());
        }
        return vault.advanceDelivery(receipt.owner(), receipt.id(), remaining);
    }

    // Only lengths and Telegram identifiers are journalled. Text stays in the encrypted checkpoint.
    @Scheduled(fixedDelay = 15000)
    void scheduleReceiptRetry() {
        notices.execute(this::retryReceipts);
    }

    synchronized void retryReceipts() {
        if (!vault.enabled()) return;
        for (var receipt : vault.receipts()) {
            long owner = receipt.owner();
            OwnerLock lock = lockOwner(owner);
            try {
                if (jobs.containsKey(owner) || !vault.hasReceipt(owner, receipt.id())) continue;
                var recovery = vault.recovery(owner, receipt.id());
                if (recovery.isPresent()) {
                    String export = recovery.get().exportId();
                    var text = vault.checkpointText(owner, receipt.id());
                    if (text.isPresent() && text.get().length() > receipt.remaining()) {
                        String tail = receipt.remaining() == 0 ? null
                                : text.get().substring(text.get().length() - receipt.remaining());
                        acknowledge(receipt, export, recovery.get().provider(), tail);
                    }
                    if (receipt.remaining() == 0) moveAnswerKeyboard(owner, export, receipt.messageId());
                }
                retireStatusCard(owner, receipt.obsolete());
                vault.clearReceipt(receipt);
            } catch (org.springframework.dao.DataAccessException | AiVault.Unavailable unavailable) {
                LOG.warn("Recap acknowledgement still pending");
            } finally {
                unlockOwner(owner, lock);
            }
        }
        for (var old : vault.pendingKeyboards()) {
            if (messenger.removeInlineKeyboard(old.owner(), old.messageId())) {
                vault.keyboardRemoved(old.owner(), old.messageId());
            }
        }
    }

    private record PublishedPart(int messageId, int obsoleteStatusId) { }

    private PublishedPart publishAnswerPart(long owner, Job job, String text, InlineKeyboardMarkup keyboard) {
        synchronized (job.statusLock) {
            synchronized (job) {
                checkActive(job);
                job.sendingLastPart = keyboard != null;
            }
            int statusId = job.statusMessageId;
            if (statusId > 0 && messenger.tryEditSensitiveText(owner, statusId, text,
                    keyboard == null ? markup(List.of()) : keyboard)) {
                job.statusMessageId = 0;
                return new PublishedPart(statusId, 0);
            }
            int sent = messenger.sendSensitiveGetId(owner, text, keyboard);
            if (sent == 0) {
                return new PublishedPart(0, 0);
            }
            job.statusMessageId = 0;
            return new PublishedPart(sent, statusId);
        }
    }

    private void retireStatusCard(long owner, int statusId) {
        if (statusId > 0 && !messenger.deleteSensitiveMessage(owner, statusId)) {
            messenger.removeInlineKeyboard(owner, statusId);
        }
    }

    private InlineKeyboardMarkup answerKeyboard(long owner, Flow flow, String deliveryId) {
        List<InlineKeyboardRow> rows = new ArrayList<>();
        if (deliveryId != null) {
            rows.add(row(label(owner, "another_question"), "ai:another:" + deliveryId));
        }
        rows.add(row(label(owner, "return_export"), "ai:export:" + flow.exportId + ":answer"));
        rows.add(row(label(owner, "profile"), "ai:pass:answer"));
        return markup(rows);
    }

    private boolean legacyAnswerCard(Message message) {
        var keyboard = message.getReplyMarkup();
        return keyboard != null && keyboard.getKeyboard() != null && keyboard.getKeyboard().stream()
                .flatMap(List::stream).anyMatch(b -> String.valueOf(b.getCallbackData()).startsWith("ai:another:"));
    }

    private void rememberLegacyAnswer(long owner, String exportId, int messageId) {
        if (messageId > 0 && vault.answerMessage(owner, exportId) == 0) {
            vault.rememberAnswerMessage(owner, exportId, messageId);
        }
    }

    private void moveAnswerKeyboard(long owner, String exportId, int messageId) {
        int previous = vault.answerMessage(owner, exportId);
        if (previous > 0 && previous != messageId) {
            // Queue cleanup before replacing the sole reference to the old keyboard.
            vault.retryKeyboard(owner, previous);
        }
        vault.rememberAnswerMessage(owner, exportId, messageId);
        if (previous > 0 && previous != messageId && messenger.removeInlineKeyboard(owner, previous)) {
            vault.keyboardRemoved(owner, previous);
        }
    }

    private static InlineKeyboardMarkup markup(List<InlineKeyboardRow> rows) {
        return InlineKeyboardMarkup.builder().keyboard(rows).build();
    }

    enum CancelNotice {
        QUEUED, STARTED
    }

    CancelNotice stopAnalysis(long owner) {
        Job job = jobs.get(owner);
        if (job == null) {
            var pending = managed() ? quota.cancelPending(owner) : java.util.Optional.<Integer>empty();
            pending.filter(id -> id > 0).ifPresent(id -> notices.execute(() -> retireStatusCard(owner, id)));
            return pending.isPresent() ? CancelNotice.QUEUED : null;
        }
        CancelNotice notice;
        synchronized (job) {
            if (job.sendingLastPart || job.stage.get().terminal || jobs.get(owner) != job) {
                return null;
            }
            // Keep the slot until the sender checkpoints the acknowledged suffix.
            if (job.stage.get() != RecapStage.DELIVERING) {
                jobs.remove(owner, job);
            }
            job.cancelled.set(true);
            notice = job.started ? CancelNotice.STARTED : CancelNotice.QUEUED;
            job.stage.set(RecapStage.CANCELLED);
        }
        requestRecapStatus(owner, job);
        if (job.entry != null) quota.release(job.entry);
        // The fixed-size executor still owns any provider call already in progress.
        removeQueuedAnalysis(job);
        return notice;
    }

    private ThreadPoolExecutor executor(Job job) {
        return job.entry == null ? requests : managedRequests;
    }

    private void removeQueuedAnalysis(Job job) {
        if (executor(job).remove(job.task)) {
            job.task.cancel(false);
            stopTimeout(job);
        }
    }

    void invalidateCurrentFlow(long owner) {
        Flow flow = flows.get(owner);
        if (flow != null) {
            flow.cancelled = true;
            SnapshotDownload download = flow.download;
            if (download != null) {
                download.cancelDownload();
            }
        }
    }

    boolean clearCancelledFlow(long owner) {
        OwnerLock lock = lockOwner(owner);
        try {
            return clear(owner);
        } finally {
            unlockOwner(owner, lock);
        }
    }

    void notifyCancellation(long owner, CancelNotice notice, boolean cleared) {
        if (notice == CancelNotice.STARTED) {
            say(owner, "cancel_sent");
        } else if (notice != null || cleared) {
            say(owner, "cancelled");
        }
    }

    @Scheduled(fixedDelay = 60_000)
    void expire() {
        flows.forEach((owner, flow) -> {
            if (flow.expired(now.get())) {
                OwnerLock lock = lockOwner(owner);
                try {
                    if (flows.get(owner) == flow) {
                        clear(owner);
                    }
                } finally {
                    unlockOwner(owner, lock);
                }
            }
        });
    }

    @PreDestroy
    void shutdown() {
        var pools = List.of(requests, managedRequests, scheduledDownloads, keyChecks, deadlines, notices, recapNotices);
        pools.forEach(ThreadPoolExecutor::shutdownNow);
        // A worker can still be checkpointing the last Telegram acknowledgement.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        try {
            for (var pool : pools) {
                if (!pool.awaitTermination(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    LOG.warn("AI worker shutdown timed out");
                    break;
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void replace(long owner, Flow flow) {
        synchronized (flows) {
            if (!flows.containsKey(owner) && flows.size() >= 2_000) {
                throw new AiVault.Unavailable();
            }
            discardFlow(owner, flows.put(owner, flow));
        }
    }

    private boolean clear(long owner) {
        Flow old = flows.remove(owner);
        discardFlow(owner, old);
        return old != null;
    }

    private void discardFlow(long owner, Flow old) {
        if (old != null) {
            discardPending(old);
            if (old.download != null) {
                old.download.cancelDownload();
                if (old.screenId > 0) {
                    messenger.tryEditMessageWithoutKeyboardWithOutcome(owner, old.screenId, label(owner, "cancelled"));
                }
            }
            if (old.replyPromptId > 0) {
                messenger.deleteSensitiveMessage(owner, old.replyPromptId);
            }
        }
    }

    private static void discardPending(Flow flow) {
        if (flow.pendingKey != null) {
            Arrays.fill(flow.pendingKey, (byte) 0);
            flow.pendingKey = null;
        }
    }

    private static String action(Flow flow, String verb, String arg) {
        return PREFIX + verb + ":" + flow.nonce + (arg.isEmpty() ? "" : ":" + arg);
    }

    private static InlineKeyboardRow row(String label, String action) {
        return new InlineKeyboardRow(button(label, action));
    }

    private static InlineKeyboardButton button(String label, String action) {
        return InlineKeyboardButton.builder().text(label).callbackData(action).build();
    }


    static String telegramButtonLabel(String label) {
        int length = label.codePointCount(0, label.length());
        if (length <= 64) {
            return label;
        }
        int left = 47;
        int right = 16;
        int leftEnd = label.offsetByCodePoints(0, left);
        int rightStart = label.offsetByCodePoints(0, length - right);
        return label.substring(0, leftEnd) + "…" + label.substring(rightStart);
    }

    private void say(long owner, String key) {
        messenger.sendSensitive(owner, label(owner, key), null);
    }

    private BotLanguage language(long owner) {
        try {
            return users.getLanguage(owner).flatMap(BotLanguage::fromCode).orElse(BotLanguage.EN);
        } catch (RuntimeException ex) {
            return BotLanguage.EN;
        }
    }

    private String label(long owner, String key, Object... args) {
        return i18n.msg(language(owner), "bot.ai." + key, args);
    }

    private String backLabel(long owner) {
        return i18n.msg(language(owner), "bot.button.back");
    }

    private List<InlineKeyboardRow> keyCancelRows(long owner, Flow flow) {
        return List.of(row(label(owner, "cancel_action"), "ai:cancelkey:" + flow.nonce));
    }

    private void keyStatus(long owner, Flow flow, String status) {
        if (flow.screenId > 0) {
            screen(owner, flow.screenId, label(owner, status), keyCancelRows(owner, flow));
        } else {
            say(owner, status);
        }
    }

    private void restartKeyInput(long owner, Flow flow, String error) {
        if (flow.screenId <= 0) {
            say(owner, error);
            error = null;
        }
        beginKey(owner, flow.provider, flow.expectedRevision, flow.screenId, error);
    }

    private void showKeysResult(long owner, int screenId, String result) {
        if (screenId <= 0) {
            say(owner, result);
            result = null;
        }
        showKeys(owner, screenId, result);
    }

    private void finishKeyScreen(long owner, Flow flow, String result) {
        if (flow.setupParent != null && !flow.setupParent.expired(now.get())) {
            Flow parent = flow.setupParent;
            parent.screenId = flow.screenId;
            replace(owner, parent);
            pickRecapProfile(owner, parent, result);
        } else if (flow.screenId > 0 || result == null) {
            showKeys(owner, flow.screenId, result);
        } else {
            say(owner, result);
        }
    }

    private void screen(long owner, int messageId, String message, List<InlineKeyboardRow> rows) {
        if (messageId > 0) {
            var keyboard = InlineKeyboardMarkup.builder().keyboard(rows).build();
            if (messenger.tryEditMessageWithOutcome(owner, messageId, message, keyboard)
                    != BotMessenger.EditOutcome.UPDATED) {
                int replacement = messenger.sendAiStatusGetId(owner, message, keyboard);
                if (stars != null) stars.copyNavigation(owner, messageId, replacement);
                Flow active = flows.get(owner);
                if (active != null && active.screenId == messageId && replacement > 0) {
                    active.screenId = replacement;
                }
            }
        } else {
            send(owner, message, rows);
        }
    }

    private void send(long owner, String message, List<InlineKeyboardRow> rows) {
        messenger.sendSensitive(owner, message, InlineKeyboardMarkup.builder().keyboard(rows).build());
    }
}
