package com.tcleaner.bot;

import com.tcleaner.ai.AiAnalysis;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import jakarta.annotation.PreDestroy;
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
import java.util.function.Supplier;

@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class BotAiFlow {
    private static final Duration TTL = Duration.ofMinutes(10);
    private static final Duration ANALYSIS_TIMEOUT = Duration.ofMinutes(2);
    private static final String PREFIX = "ai:";
    private static final String ID_PATTERN = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private enum Step { KEY, ISSUER, VERIFY, PROBE, LOADING, PROVIDER, MODEL, CUSTOM_MODEL, INSTRUCTION, CONFIRM }

    private static final class Flow {
        final String nonce = UUID.randomUUID().toString();
        final Instant expiry;
        Step step;
        String exportId;
        String provider;
        AiProviders.Model model;
        AiVault.Credential credential;
        byte[] pendingKey;
        String instruction;
        int replyPromptId;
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

    private static final class Job {
        final AtomicBoolean cancelled = new AtomicBoolean();
        final Instant deadline;
        volatile boolean started;
        FutureTask<Void> task;
        volatile ScheduledFuture<?> timeout;

        Job(Instant deadline) {
            this.deadline = deadline;
        }
    }

    private static final class AnalysisDeadlineExceeded extends RuntimeException { }

    private static final class OwnerLock extends ReentrantLock {
        int users;
    }

    private final Map<Long, OwnerLock> ownerLocks = new ConcurrentHashMap<>();
    private final Map<Long, Flow> flows = new ConcurrentHashMap<>();
    private final Map<Long, Job> jobs = new ConcurrentHashMap<>();
    private final Map<String, SnapshotDownload> snapshotDownloads = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8));
    private final ThreadPoolExecutor keyChecks = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8));
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1);
    private final ThreadPoolExecutor notices = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), new ThreadPoolExecutor.DiscardPolicy());
    private final AiVault vault;
    private final AiProviders providers;
    private final BotMessenger messenger;
    private final BotI18n i18n;
    private final BotUserUpserter users;
    private final Supplier<Instant> now;

    @org.springframework.beans.factory.annotation.Autowired
    public BotAiFlow(AiVault vault, AiProviders providers, BotMessenger messenger,
                     BotI18n i18n, BotUserUpserter users) {
        this(vault, providers, messenger, i18n, users, Instant::now);
    }

    BotAiFlow(AiVault vault, AiProviders providers, BotMessenger messenger,
              BotI18n i18n, BotUserUpserter users, Supplier<Instant> now) {
        this.vault = vault;
        this.providers = providers;
        this.messenger = messenger;
        this.i18n = i18n;
        this.users = users;
        this.now = now;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    private OwnerLock lockOwner(long owner) {
        OwnerLock lock = ownerLocks.compute(owner, (id, current) -> {
            OwnerLock entry = current == null ? new OwnerLock() : current;
            entry.users++;
            return entry;
        });
        lock.lock();
        return lock;
    }

    private void unlockOwner(long owner, OwnerLock lock) {
        lock.unlock();
        ownerLocks.computeIfPresent(owner, (id, current) -> --current.users == 0 ? null : current);
    }

    static boolean isAiCallback(String data) {
        return data != null && data.startsWith(PREFIX);
    }

    boolean isInteractive(long owner) {
        return flows.containsKey(owner);
    }

    boolean canCancel(long owner) {
        return flows.containsKey(owner) || jobs.containsKey(owner);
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
            String[] args = data.split(":", -1);
            String action = args[1];
            switch (action) {
                case "keys" -> showKeys(owner);
                case "large" -> say(owner, "too_large");
                case "add" -> beginKey(owner, null, null);
                case "custom" -> beginKey(owner, providers.get(args[2]).id(), null);
                case "export" -> openExport(owner, validatedId(args[2]));
                case "offer" -> requestSnapshot(owner, validatedId(args[2]), message);
                case "replace" -> beginKey(owner, providers.get(args[2]).id(), null);
                case "remove" -> removeKey(owner, args[2], validatedId(args[3]));
                default -> {
                    Flow flow = flows.get(owner);
                    if (flow == null || flow.expired(now.get()) || !flow.nonce.equals(args[2])) {
                        say(owner, "expired");
                    } else {
                        String arg = args.length == 4 ? args[3] : "";
                        handleAction(owner, flow, action, arg, admission);
                    }
                }
            }
        } catch (RuntimeException ex) {
            say(owner, "unavailable");
        }
        return true;
    }

    private static String validatedId(String id) {
        if (!id.matches(ID_PATTERN)) {
            throw new AiVault.Unavailable();
        }
        return id;
    }

    private void removeKey(long owner, String provider, String revision) {
        if (vault.delete(owner, provider, revision)) {
            clear(owner);
            say(owner, "deleted");
        } else {
            say(owner, "expired");
        }
        showKeys(owner);
    }

    public boolean message(Message message) {
        if (message.getFrom() == null) {
            return false;
        }
        long owner = message.getFrom().getId();
        if (owner <= 0 || !message.getChatId().equals(owner)) {
            return false;
        }
        OwnerLock lock = lockOwner(owner);
        try {
            return handleMessage(owner, message);
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private boolean handleMessage(long owner, Message message) {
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
        if (flow == null || !isReply
                || flow.step != Step.KEY && flow.step != Step.INSTRUCTION && flow.step != Step.CUSTOM_MODEL) {
            if (AiProviders.recognizableKey(text)) {
                messenger.deleteSensitiveMessage(owner, message.getMessageId());
                say(owner, "key_outside");
                return true;
            }
            return false;
        }
        try {
            if (flow.step == Step.KEY) {
                messenger.deleteSensitiveMessage(owner, message.getMessageId());
                receiveKey(owner, flow, text);
            } else if (flow.step == Step.CUSTOM_MODEL) {
                if (text != null && text.matches("[a-zA-Z0-9._:/-]{1,120}")
                        && !text.contains("://") && !AiProviders.recognizableKey(text)) {
                    flow.model = new AiProviders.Model(text, flow.model.inputBudget(), null, null);
                    askInstruction(owner, flow);
                } else {
                    if (AiProviders.recognizableKey(text)) {
                        messenger.deleteSensitiveMessage(owner, message.getMessageId());
                    }
                    say(owner, "custom_model");
                }
            } else if (AiProviders.recognizableKey(text)) {
                messenger.deleteSensitiveMessage(owner, message.getMessageId());
                say(owner, "key_outside");
            } else if (text != null && !text.isBlank() && text.length() <= 2_000) {
                confirm(owner, flow, text);
            } else {
                say(owner, "instruction_invalid");
            }
        } catch (RuntimeException ex) {
            say(owner, "unavailable");
        }
        return true;
    }

    private void beginKey(long owner, String provider, String exportId) {
        Flow flow = new Flow(Step.KEY, now.get());
        flow.provider = provider;
        flow.exportId = exportId;
        replace(owner, flow);
        flow.replyPromptId = messenger.askSensitiveReply(owner, label(owner, "send_key"));
    }

    private void showKeys(long owner) {
        List<InlineKeyboardRow> rows = new ArrayList<>();
        rows.add(row(label(owner, "add"), "ai:add"));
        providers.adapters().stream().filter(p -> AiProviders.isCustom(p.id())).forEach(provider ->
                rows.add(row(label(owner, "add_custom", provider.label()), "ai:custom:" + provider.id())));
        for (var key : vault.credentials(owner)) {
            var provider = providers.adapters().stream().filter(p -> p.id().equals(key.provider())).findFirst();
            var remove = button(label(owner, "remove"), "ai:remove:" + key.provider() + ":" + key.revision());
            if (provider.isPresent()) {
                rows.add(new InlineKeyboardRow(button(provider.get().label() + " · "
                        + label(owner, key.verified() ? "replace" : "replace_pending"),
                        "ai:replace:" + key.provider()), remove));
            } else {
                rows.add(row(label(owner, "remove_retired"), remove.getCallbackData()));
            }
        }
        send(owner, label(owner, "keys_title"), rows);
    }

    private void receiveKey(long owner, Flow flow, String value) {
        if (!AiProviders.looksLikeKey(value)
                || flow.provider != null && !AiProviders.accepts(flow.provider, value)) {
            say(owner, "invalid_key");
            return;
        }
        String hint = flow.provider == null ? AiProviders.detect(value) : flow.provider;
        byte[] input = value.getBytes(StandardCharsets.US_ASCII);
        if (hint != null) {
            verify(owner, flow, hint, input);
            return;
        }
        try {
            flow.pendingKey = vault.seal(input, binding(owner, flow));
        } finally {
            Arrays.fill(input, (byte) 0);
        }
        flow.step = Step.ISSUER;
        var rows = providers.adapters().stream().filter(p -> AiProviders.accepts(p.id(), value))
                .map(p -> row(p.label(), action(flow, "issuer", p.id()))).toList();
        send(owner, label(owner, "issuer"), rows);
    }

    private static String binding(long owner, Flow flow) {
        return "pending:" + owner + ":" + flow.nonce;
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
        try {
            keyChecks.execute(() -> verifyAndSave(owner, flow, provider, sealed));
            say(owner, "checking");
        } catch (RejectedExecutionException ex) {
            flow.step = Step.KEY;
            say(owner, "busy");
        }
    }

    private void verifyAndSave(long owner, Flow flow, String provider, byte[] sealed) {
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
                var result = adapter.verify(key);
                OwnerLock ownerLock1 = lockOwner(owner);
                try {
                    if (!isCurrent(owner, flow)) {
                        return;
                    }
                    if (result == AiProviders.Verification.DEFERRED) {
                        offerProbe(owner, flow, adapter, sealed.clone());
                    } else {
                        saveVerified(owner, flow, provider, key);
                    }
                } finally {
                    unlockOwner(owner, ownerLock1);
                }
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } catch (AiProviders.Failure ex) {
            keyFailure(owner, flow, "error_" + ex.error().name().toLowerCase(java.util.Locale.ROOT));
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
        vault.save(owner, provider, key, true);
        clear(owner);
        say(owner, "saved");
        if (flow.exportId != null) {
            openExport(owner, flow.exportId);
        }
    }

    private void offerProbe(long owner, Flow flow, AiProviders.Adapter provider, byte[] candidate) {
        var model = provider.models().getFirst();
        flow.provider = provider.id();
        flow.model = model;
        flow.pendingKey = candidate;
        flow.step = Step.PROBE;
        String price = model.inputPrice() == null || model.outputPrice() == null
                ? label(owner, "unknown_price")
                : label(owner, "probe_rates", model.inputPrice().toPlainString(), model.outputPrice().toPlainString());
        send(owner, label(owner, "probe_prompt", provider.label(), model.id(), price),
                List.of(row(label(owner, "probe"), action(flow, "probe", ""))));
    }

    private void dispatchProbe(long owner, Flow flow) {
        try {
            keyChecks.execute(() -> probeAndSave(owner, flow));
            flow.step = Step.VERIFY;
            say(owner, "checking");
        } catch (RejectedExecutionException ex) {
            say(owner, "busy");
        }
    }

    private void probeAndSave(long owner, Flow flow) {
        try {
            byte[] key;
            OwnerLock ownerLock0 = lockOwner(owner);
            try {
                if (!isCurrent(owner, flow)) {
                    return;
                }
                key = vault.open(flow.pendingKey, binding(owner, flow));
                discardPending(flow);
            } finally {
                unlockOwner(owner, ownerLock0);
            }
            try {
                providers.get(flow.provider).probe(key, flow.model);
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
            keyFailure(owner, flow, "error_" + ex.error().name().toLowerCase(java.util.Locale.ROOT));
        } catch (RuntimeException ex) {
            keyFailure(owner, flow, "unavailable");
        }
    }

    private void keyFailure(long owner, Flow flow, String key) {
        OwnerLock lock = lockOwner(owner);
        try {
            if (isCurrent(owner, flow)) {
                say(owner, key);
                beginKey(owner, flow.provider, flow.exportId);
            }
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private void requestSnapshot(long owner, String id, Message message) {
        int messageId = message.getMessageId();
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
                        openExport(owner, id);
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
                say(owner, reason);
            }
        } finally {
            unlockOwner(owner, lock);
        }
    }

    private void openExport(long owner, String exportId) {
        byte[] content = vault.export(owner, exportId);
        Arrays.fill(content, (byte) 0);
        var enabledProviders = providers.adapters().stream().map(AiProviders.Adapter::id).toList();
        var credentials = vault.credentials(owner).stream()
                .filter(key -> enabledProviders.contains(key.provider())).toList();
        if (credentials.isEmpty()) {
            Flow flow = new Flow(Step.PROVIDER, now.get());
            flow.exportId = exportId;
            replace(owner, flow);
            send(owner, label(owner, "need_key"), List.of(row(label(owner, "add"), action(flow, "setup", ""))));
            return;
        }
        Flow flow = new Flow(Step.PROVIDER, now.get());
        flow.exportId = exportId;
        replace(owner, flow);
        if (credentials.size() == 1) {
            selectProvider(owner, flow, credentials.getFirst().provider());
        } else {
            send(owner, label(owner, "provider"), credentials.stream()
                    .map(c -> row(providers.get(c.provider()).label(), action(flow, "pick", c.provider())))
                    .toList());
        }
    }

    private void selectProvider(long owner, Flow flow, String id) {
        flow.credential = vault.credentials(owner).stream().filter(c -> c.provider().equals(id))
                .findFirst().orElseThrow(AiVault.Unavailable::new);
        flow.provider = id;
        flow.model = providers.get(id).models().getFirst();
        askInstruction(owner, flow);
    }

    private void askInstruction(long owner, Flow flow) {
        flow.step = Step.INSTRUCTION;
        send(owner, label(owner, "instruction", providers.get(flow.provider).label(), flow.model.id()), List.of(
                row(label(owner, "summary"), action(flow, "summary", "")),
                row(label(owner, "models"), action(flow, "models", ""))));
        flow.replyPromptId = messenger.askSensitiveReply(owner, label(owner, "reply_instruction"));
    }

    private static final Map<String, Step> ACTION_STAGES = Map.of(
            "issuer", Step.ISSUER, "setup", Step.PROVIDER, "pick", Step.PROVIDER,
            "models", Step.INSTRUCTION, "summary", Step.INSTRUCTION,
            "model", Step.MODEL, "custommodel", Step.MODEL, "send", Step.CONFIRM, "probe", Step.PROBE);

    private void handleAction(long owner, Flow flow, String action, String argument, BotWorkAdmission admission) {
        if (flow.step != ACTION_STAGES.get(action)) {
            say(owner, "expired");
            return;
        }
        switch (action) {
            case "issuer" -> selectIssuer(owner, flow, providers.get(argument));
            case "setup" -> beginKey(owner, null, flow.exportId);
            case "pick" -> selectProvider(owner, flow, argument);
            case "models" -> showModels(owner, flow);
            case "custommodel" -> {
                if (!AiProviders.isCustom(flow.provider)) {
                    throw new AiVault.Unavailable();
                }
                flow.step = Step.CUSTOM_MODEL;
                flow.replyPromptId = messenger.askSensitiveReply(owner, label(owner, "custom_model"));
            }
            case "model" -> {
                flow.model = providers.get(flow.provider).models().get(Integer.parseInt(argument));
                askInstruction(owner, flow);
            }
            case "summary" -> confirm(owner, flow, AiAnalysis.SUMMARY);
            case "send" -> dispatch(owner, flow, admission);
            case "probe" -> dispatchProbe(owner, flow);
            default -> throw new AiVault.Unavailable();
        }
    }

    private void selectIssuer(long owner, Flow flow, AiProviders.Adapter issuer) {
        byte[] key = vault.open(flow.pendingKey, binding(owner, flow));
        discardPending(flow);
        if (!AiProviders.accepts(issuer.id(), new String(key, StandardCharsets.US_ASCII))) {
            Arrays.fill(key, (byte) 0);
            flow.step = Step.KEY;
            say(owner, "invalid_key");
            return;
        }
        verify(owner, flow, issuer.id(), key);
    }

    private void showModels(long owner, Flow flow) {
        flow.step = Step.MODEL;
        var models = providers.get(flow.provider).models();
        List<InlineKeyboardRow> rows = new ArrayList<>();
        for (int i = 0; i < models.size(); i++) {
            rows.add(row(models.get(i).id(), action(flow, "model", Integer.toString(i))));
        }
        if (AiProviders.isCustom(flow.provider)) {
            rows.add(row(label(owner, "custom_model_button"), action(flow, "custommodel", "")));
        }
        send(owner, label(owner, "models"), rows);
    }

    private AiAnalysis.Prepared prepare(long owner, Flow flow, String instruction) {
        byte[] content = vault.export(owner, flow.exportId);
        try {
            return AiAnalysis.prepare(content, flow.model, instruction);
        } finally {
            Arrays.fill(content, (byte) 0);
        }
    }

    private void confirm(long owner, Flow flow, String instruction) {
        AiAnalysis.Prepared plan;
        try {
            plan = prepare(owner, flow, instruction);
        } catch (AiVault.Unavailable ex) {
            say(owner, "too_large");
            return;
        }
        flow.instruction = instruction;
        flow.step = Step.CONFIRM;
        String price = plan.price(flow.model);
        send(owner, label(owner, "confirm", providers.get(flow.provider).label(), flow.model.id(),
                plan.bytes(), plan.inputUnits(), plan.chunks().size(),
                price == null ? label(owner, "unknown_price") : "USD " + price),
                List.of(row(label(owner, "send"), action(flow, "send", ""))));
    }

    private void dispatch(long owner, Flow flow, BotWorkAdmission admission) {
        Job job = new Job(now.get().plus(ANALYSIS_TIMEOUT));
        job.task = new FutureTask<>(() -> analyze(owner, job, flow, admission), null);
        Boolean registered = admission.start(() -> jobs.putIfAbsent(owner, job) == null);
        if (registered == null) {
            return;
        }
        if (!registered) {
            say(owner, "busy");
            return;
        }
        try {
            job.timeout = deadlines.schedule(() -> expireAnalysis(owner, job),
                    ANALYSIS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            requests.execute(job.task);
            clear(owner);
            if (job.cancelled.get()) {
                removeQueuedAnalysis(job);
            } else {
                say(owner, "queued");
            }
        } catch (RejectedExecutionException ex) {
            stopTimeout(job);
            jobs.remove(owner, job);
            say(owner, "busy");
        }
    }

    private void expireAnalysis(long owner, Job job) {
        boolean notify;
        synchronized (job) {
            notify = jobs.remove(owner, job) && !job.cancelled.get();
            job.cancelled.set(true);
        }
        requests.remove(job.task);
        job.task.cancel(true);
        if (notify) {
            notices.execute(() -> say(owner, "analysis_timeout"));
        }
    }

    private void checkActive(Job job) {
        if (job.cancelled.get()) {
            throw new CancellationException();
        }
        if (!job.deadline.isAfter(now.get())) {
            throw new AnalysisDeadlineExceeded();
        }
    }

    private void analyze(long owner, Job job, Flow flow, BotWorkAdmission admission) {
        try {
            checkActive(job);
            var plan = prepare(owner, flow, flow.instruction);
            var provider = providers.get(flow.provider);
            String answer = AiAnalysis.run(plan, chunk -> {
                checkActive(job);
                byte[] key = vault.openKey(owner, flow.credential);
                try {
                    if (admission.start(() -> {
                        synchronized (job) {
                            checkActive(job);
                            job.started = true;
                            return Boolean.TRUE;
                        }
                    }) == null) {
                        throw new CancellationException();
                    }
                    String result = provider.generate(key, flow.model, flow.instruction, chunk);
                    if (result.contains(new String(key, StandardCharsets.US_ASCII))) {
                        throw new AiProviders.Failure(AiProviders.Error.RESPONSE);
                    }
                    return result;
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
            }, job.cancelled::get, label(owner, "sources"), label(owner, "no_sources"));
            checkActive(job);
            vault.markVerified(owner, flow.credential);
            deliver(owner, job, answer);
        } catch (AnalysisDeadlineExceeded ex) {
            reportJob(owner, job, "analysis_timeout");
        } catch (CancellationException ignored) {
            // The chat already received the cancellation result.
        } catch (AiProviders.Failure ex) {
            reportJob(owner, job, "error_" + ex.error().name().toLowerCase(java.util.Locale.ROOT));
        } catch (RuntimeException ex) {
            reportJob(owner, job, "unavailable");
        } finally {
            stopTimeout(job);
            jobs.remove(owner, job);
        }
    }

    private void reportJob(long owner, Job job, String message) {
        if (!job.cancelled.get() && jobs.remove(owner, job)) {
            say(owner, message);
        }
    }

    private static void stopTimeout(Job job) {
        if (job.timeout != null) {
            job.timeout.cancel(false);
        }
    }

    private void deliver(long owner, Job job, String answer) {
        for (int from = 0; from < answer.length();) {
            synchronized (job) {
                checkActive(job);
            }
            int end = Math.min(from + 3500, answer.length());
            if (end < answer.length() && Character.isHighSurrogate(answer.charAt(end - 1))) {
                end--;
            }
            messenger.sendSensitive(owner, answer.substring(from, end), null);
            from = end;
        }
    }

    enum CancelNotice {
        QUEUED, STARTED
    }

    CancelNotice stopAnalysis(long owner) {
        Job job = jobs.get(owner);
        if (job == null) {
            return null;
        }
        CancelNotice notice;
        synchronized (job) {
            if (job.cancelled.getAndSet(true)) {
                return null;
            }
            notice = job.started ? CancelNotice.STARTED : CancelNotice.QUEUED;
            jobs.remove(owner, job);
        }
        // The fixed-size executor still owns any provider call already in progress.
        removeQueuedAnalysis(job);
        return notice;
    }

    private void removeQueuedAnalysis(Job job) {
        if (requests.remove(job.task)) {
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
        requests.shutdownNow();
        keyChecks.shutdownNow();
        deadlines.shutdownNow();
        notices.shutdownNow();
    }

    private void replace(long owner, Flow flow) {
        synchronized (flows) {
            if (!flows.containsKey(owner) && flows.size() >= 2_000) {
                throw new AiVault.Unavailable();
            }
            discardFlow(flows.put(owner, flow));
        }
    }

    private boolean clear(long owner) {
        Flow old = flows.remove(owner);
        discardFlow(old);
        return old != null;
    }

    private void discardFlow(Flow old) {
        if (old != null) {
            discardPending(old);
            if (old.download != null) {
                old.download.cancelDownload();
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

    private void say(long owner, String key) {
        messenger.sendSensitive(owner, label(owner, key), null);
    }

    private String label(long owner, String key, Object... args) {
        BotLanguage language;
        try {
            language = users.getLanguage(owner).flatMap(BotLanguage::fromCode).orElse(BotLanguage.EN);
        } catch (RuntimeException ex) {
            language = BotLanguage.EN;
        }
        return i18n.msg(language, "bot.ai." + key, args);
    }

    private void send(long owner, String message, List<InlineKeyboardRow> rows) {
        messenger.sendSensitive(owner, message, InlineKeyboardMarkup.builder().keyboard(rows).build());
    }
}
