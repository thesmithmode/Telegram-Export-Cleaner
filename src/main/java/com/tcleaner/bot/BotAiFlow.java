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

        Flow(Step step, Instant now) {
            this.step = step;
            this.expiry = now.plus(TTL);
        }

        boolean expired(Instant now) {
            return !expiry.isAfter(now);
        }
    }

    private static final class Job {
        final AtomicBoolean cancelled = new AtomicBoolean();
        final Instant deadline;
        boolean started;
        FutureTask<Void> task;
        ScheduledFuture<?> timeout;

        Job(Instant deadline) {
            this.deadline = deadline;
        }
    }

    private static final class AnalysisDeadlineExceeded extends RuntimeException { }

    private final Map<Long, Flow> flows = new ConcurrentHashMap<>();
    private final Map<Long, Job> jobs = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8));
    private final ThreadPoolExecutor keyChecks = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8));
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1);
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

    static boolean isAiCallback(String data) {
        return data != null && data.startsWith(PREFIX);
    }

    boolean isInteractive(long owner) {
        return flows.containsKey(owner);
    }

    boolean canCancel(long owner) {
        return flows.containsKey(owner) || jobs.containsKey(owner);
    }

    public synchronized boolean callback(CallbackQuery query, Message message) {
        String data = query.getData();
        if (!isAiCallback(data)) {
            return false;
        }
        messenger.answerCallback(query.getId());
        long owner = query.getFrom().getId();
        if (owner <= 0 || !message.getChatId().equals(owner)) {
            return true;
        }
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
                        handleAction(owner, flow, action, arg);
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

    synchronized boolean cancelMessage(long owner) {
        return cancel(owner);
    }

    public synchronized boolean message(Message message) {
        if (message.getFrom() == null) {
            return false;
        }
        long owner = message.getFrom().getId();
        if (owner <= 0 || !message.getChatId().equals(owner)) {
            return false;
        }
        String text = message.hasText() ? message.getText().strip() : null;
        if (text != null && text.startsWith("/")) {
            if (text.equals("/start") || text.equals("/settings")) {
                clear(owner);
            }
            return false;
        }
        if (BotInputParser.extractUsername(text) != null) {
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
            if (AiProviders.looksLikeKey(text)) {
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
                        && !text.contains("://") && !AiProviders.looksLikeKey(text)) {
                    flow.model = new AiProviders.Model(text, flow.model.inputBudget(), null, null);
                    askInstruction(owner, flow);
                } else {
                    if (AiProviders.looksLikeKey(text)) {
                        messenger.deleteSensitiveMessage(owner, message.getMessageId());
                    }
                    say(owner, "custom_model");
                }
            } else if (AiProviders.looksLikeKey(text)) {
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
            synchronized (this) {
                if (flows.get(owner) != flow || flow.expired(now.get())) {
                    return;
                }
            }
            byte[] key = vault.open(sealed, binding(owner, flow));
            try {
                var adapter = providers.get(provider);
                var result = adapter.verify(key);
                synchronized (this) {
                    if (!isCurrent(owner, flow)) {
                        return;
                    }
                    if (result == AiProviders.Verification.DEFERRED) {
                        offerProbe(owner, flow, adapter, sealed.clone());
                    } else {
                        saveVerified(owner, flow, provider, key);
                    }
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
        return flows.get(owner) == flow && !flow.expired(now.get());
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
            synchronized (this) {
                if (!isCurrent(owner, flow)) {
                    return;
                }
                key = vault.open(flow.pendingKey, binding(owner, flow));
                discardPending(flow);
            }
            try {
                providers.get(flow.provider).probe(key, flow.model);
                synchronized (this) {
                    if (isCurrent(owner, flow)) {
                        saveVerified(owner, flow, flow.provider, key);
                    }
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

    private synchronized void keyFailure(long owner, Flow flow, String key) {
        if (flows.get(owner) == flow && !flow.expired(now.get())) {
            flow.step = Step.KEY;
            say(owner, key);
        }
    }

    private void requestSnapshot(long owner, String id, Message message) {
        int messageId = message.getMessageId();
        int bytes = vault.offerSize(owner, id, messageId);
        if (vault.hasSnapshot(owner, id)) {
            openExport(owner, id);
            return;
        }
        if (message.getDocument() == null || message.getDocument().getFileId() == null) {
            throw new AiVault.Unavailable();
        }
        String fileId = message.getDocument().getFileId();
        Flow loading = new Flow(Step.LOADING, now.get());
        try {
            requests.execute(() -> loadSnapshot(owner, id, messageId, fileId, bytes, loading));
            replace(owner, loading);
        } catch (RejectedExecutionException ex) {
            say(owner, "busy");
        }
    }

    private void loadSnapshot(long owner, String id, int messageId, String fileId, int bytes, Flow loading) {
        try {
            synchronized (this) {
                if (!isCurrent(owner, loading)) {
                    return;
                }
            }
            byte[] content = messenger.readExportDocument(fileId, bytes);
            try {
                synchronized (this) {
                    if (isCurrent(owner, loading)) {
                        vault.materialize(owner, id, messageId, content);
                        openExport(owner, id);
                    }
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

    private synchronized void reportSnapshotFailure(long owner, Flow loading, String reason) {
        if (isCurrent(owner, loading)) {
            clear(owner);
            say(owner, reason);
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

    private void handleAction(long owner, Flow flow, String action, String argument) {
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
            case "send" -> dispatch(owner, flow);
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

    private void dispatch(long owner, Flow flow) {
        Job job = new Job(now.get().plus(ANALYSIS_TIMEOUT));
        if (jobs.putIfAbsent(owner, job) != null) {
            say(owner, "busy");
            return;
        }
        try {
            job.task = new FutureTask<>(() -> analyze(owner, job, flow), null);
            requests.execute(job.task);
            job.timeout = deadlines.schedule(() -> expireAnalysis(owner, job),
                    ANALYSIS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            clear(owner);
            say(owner, "queued");
        } catch (RejectedExecutionException ex) {
            jobs.remove(owner, job);
            say(owner, "busy");
        }
    }

    private synchronized void expireAnalysis(long owner, Job job) {
        if (jobs.remove(owner, job)) {
            requests.remove(job.task);
            job.task.cancel(true);
            if (!job.cancelled.getAndSet(true)) {
                say(owner, "analysis_timeout");
            }
        }
    }

    private void checkDeadline(Job job) {
        if (!job.deadline.isAfter(now.get())) {
            throw new AnalysisDeadlineExceeded();
        }
    }

    private void analyze(long owner, Job job, Flow flow) {
        try {
            synchronized (this) {
                if (job.cancelled.get()) {
                    return;
                }
                checkDeadline(job);
            }
            var plan = prepare(owner, flow, flow.instruction);
            var provider = providers.get(flow.provider);
            String answer = AiAnalysis.run(plan, chunk -> {
                byte[] key;
                synchronized (this) {
                    if (job.cancelled.get()) {
                        throw new CancellationException();
                    }
                    checkDeadline(job);
                    key = vault.openKey(owner, flow.credential);
                    job.started = true;
                }
                try {
                    checkDeadline(job);
                    String result = provider.generate(key, flow.model, flow.instruction, chunk);
                    if (result.contains(new String(key, StandardCharsets.US_ASCII))) {
                        throw new AiProviders.Failure(AiProviders.Error.RESPONSE);
                    }
                    return result;
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
            }, job.cancelled::get, label(owner, "sources"), label(owner, "no_sources"));
            synchronized (this) {
                if (!job.cancelled.get()) {
                    checkDeadline(job);
                    vault.markVerified(owner, flow.credential);
                }
            }
            if (!job.cancelled.get()) {
                deliver(owner, answer);
            }
        } catch (AnalysisDeadlineExceeded ex) {
            reportJob(owner, job, "analysis_timeout");
        } catch (CancellationException ignored) {
            // The chat already received the cancellation result.
        } catch (AiProviders.Failure ex) {
            reportJob(owner, job, "error_" + ex.error().name().toLowerCase(java.util.Locale.ROOT));
        } catch (RuntimeException ex) {
            reportJob(owner, job, "unavailable");
        } finally {
            synchronized (this) {
                job.timeout.cancel(false);
                jobs.remove(owner, job);
            }
        }
    }

    private synchronized void reportJob(long owner, Job job, String message) {
        if (!job.cancelled.get()) {
            say(owner, message);
        }
    }

    private void deliver(long owner, String answer) {
        for (int from = 0; from < answer.length();) {
            int end = Math.min(from + 3500, answer.length());
            if (end < answer.length() && Character.isHighSurrogate(answer.charAt(end - 1))) {
                end--;
            }
            messenger.sendSensitive(owner, answer.substring(from, end), null);
            from = end;
        }
    }

    private boolean cancel(long owner) {
        boolean cleared = clear(owner);
        Job job = jobs.get(owner);
        if (job != null && !job.cancelled.getAndSet(true)) {
            say(owner, job.started ? "cancel_sent" : "cancelled");
            return true;
        } else if (cleared) {
            say(owner, "cancelled");
        }
        return cleared;
    }

    @Scheduled(fixedDelay = 60_000)
    synchronized void expire() {
        flows.keySet().removeIf(owner -> {
            Flow flow = flows.get(owner);
            if (flow != null && flow.expired(now.get())) {
                discardPending(flow);
                return true;
            }
            return false;
        });
    }

    @PreDestroy
    synchronized void shutdown() {
        requests.shutdownNow();
        keyChecks.shutdownNow();
        deadlines.shutdownNow();
    }

    private void replace(long owner, Flow flow) {
        if (!flows.containsKey(owner) && flows.size() >= 2_000) {
            throw new AiVault.Unavailable();
        }
        clear(owner);
        flows.put(owner, flow);
    }

    private boolean clear(long owner) {
        Flow old = flows.remove(owner);
        if (old != null) {
            discardPending(old);
        }
        return old != null;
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
