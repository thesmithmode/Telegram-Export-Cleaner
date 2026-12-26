package com.tcleaner.bot;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.api.methods.invoices.SendInvoice;
import org.telegram.telegrambots.meta.api.methods.invoices.CreateInvoiceLink;
import org.telegram.telegrambots.meta.api.methods.payments.RefundStarPayment;
import org.telegram.telegrambots.meta.api.methods.payments.star.EditUserStarSubscription;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.springframework.beans.factory.annotation.Autowired;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.payments.LabeledPrice;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
class BotStars {
    private final TelegramClient client;
    private final RecapPasses passes;
    private final BotI18n i18n;
    private final BotUserUpserter users;
    private final BotMessenger messenger;
    private final BotSecurityGate gate;
    private final RecapSubscriptions subscriptions;
    @Autowired private BotSessionRegistry sessions;

    BotStars(TelegramClient client, RecapPasses passes, BotI18n i18n, BotUserUpserter users,
             BotMessenger messenger, BotSecurityGate gate) {
        this(client, passes, i18n, users, messenger, gate, null);
    }

    @Autowired
    BotStars(TelegramClient client, RecapPasses passes, BotI18n i18n, BotUserUpserter users,
             BotMessenger messenger, BotSecurityGate gate, RecapSubscriptions subscriptions) {
        this.client = client;
        this.passes = passes;
        this.i18n = i18n;
        this.users = users;
        this.messenger = messenger;
        this.gate = gate;
        this.subscriptions = subscriptions;
    }

    // A management message can outlive its contract. Keep callback_data under Telegram's 64-byte limit.
    static String renewalAction(RecapSubscriptions.State state, boolean cancel) {
        String contract = state.charge() + ":" + state.expires() + ":" + state.updated();
        return (cancel ? "ai:sub:cancel:" : "ai:sub:resume:")
                + java.util.UUID.nameUUIDFromBytes(contract.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static final String DOWNGRADE = "ai:plan:downgrade:confirm:";
    private static final String REPLACE = "ai:plan:replace:";
    private static final String UPGRADE = "ai:plan:upgrade:confirm:";

    // Fixed size even for long Telegram charge IDs (62 bytes for a downgrade).
    private static String planAction(String prefix, RecapSubscriptions.State state, RecapSubscriptions.Plan target) {
        String selection = prefix + state.charge() + ":" + state.expires() + ":" + state.updated()
                + ":" + state.plan() + ":" + target.id() + ":" + target.revision() + ":" + target.offeredQuota();
        return prefix + java.util.UUID.nameUUIDFromBytes(selection.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private RecapSubscriptions.Plan confirmedPlan(long owner, String data, String prefix, RecapSubscriptions.State state) {
        if (state == null) return null;
        return subscriptions.plans(owner).stream().filter(plan -> planAction(prefix, state, plan).equals(data))
                .findFirst().orElse(null);
    }

    RecapSubscriptions.State subscriptionState(long owner) {
        return subscriptions.state(owner);
    }

    boolean hasUpgrade(long owner) {
        if (subscriptions == null || !passes.recurringEnabled()) return false;
        var state = subscriptions.state(owner);
        if (state == null) return subscriptions.exhaustedAfterRefund(owner) && !subscriptions.plans(owner).isEmpty();
        if (state.renewalImminent()) return false;
        var plans = subscriptions.plans(owner);
        if (plans.isEmpty()) return false;
        var balance = subscriptions.balance(owner);
        return balance.canReplace(state) && (balance.exhausted() || plans.stream().anyMatch(plan -> isUpgrade(state, plan)));
    }

    private boolean isUpgrade(RecapSubscriptions.State state, RecapSubscriptions.Plan plan) {
        return state != null && !state.plan().equals(plan.id()) && plan.price() > state.paidPrice();
    }

    boolean subscription(long owner, String data) {
        return subscription(owner, data, 0);
    }

    // Each Telegram message is an independent menu. Never replay a payment or key mutation.
    private record Card(long owner, int id) {}
    private record Trail(List<String> pages, BotAiFlow.ResultCard recap) {}
    private final Cache<Card, Trail> navigation = Caffeine.newBuilder()
            .maximumSize(10_000).expireAfterAccess(Duration.ofHours(1)).build();

    void startFromRecap(long owner, int screenId, BotAiFlow.ResultCard recap) {
        navigation.put(new Card(owner, screenId), new Trail(List.of("ai:backrecap"), recap));
    }

    BotAiFlow.ResultCard takeRecap(long owner, int screenId) {
        var trail = navigation.asMap().remove(new Card(owner, screenId));
        return trail == null ? null : trail.recap();
    }

    void visit(long owner, int screenId, String page) {
        if (screenId <= 0 || !List.of("ai:plans", "ai:upgrades", "ai:pass", "ai:keys", "ai:sub:manage",
                "billing:terms", "billing:support").contains(page)) return;
        navigation.asMap().compute(new Card(owner, screenId), (key, previous) -> {
            var path = previous == null ? new ArrayList<String>() : new ArrayList<>(previous.pages());
            int index = path.indexOf(page);
            if (index >= 0) path.subList(index + 1, path.size()).clear();
            else path.add(page);
            return new Trail(List.copyOf(path), previous == null ? null : previous.recap());
        });
    }

    void resetNavigation(long owner, int screenId) {
        navigation.invalidate(new Card(owner, screenId));
    }

    void copyNavigation(long owner, int from, int to) {
        var path = navigation.getIfPresent(new Card(owner, from));
        if (path != null && to > 0) navigation.put(new Card(owner, to), path);
    }

    String backAction(long owner, int screenId, String fallback) {
        var path = navigation.getIfPresent(new Card(owner, screenId));
        if (path != null && path.pages().size() > 1) return path.pages().get(path.pages().size() - 2);
        if (screenId > 0 && sessions != null) {
            UserSession session = sessions.get(owner);
            if (session.panelId() == screenId && session.getState() == UserSession.State.AWAITING_DATE_CHOICE) {
                return session.bind(ExportBot.CB_BACK_TO_DATE_CHOICE);
            }
        }
        return fallback;
    }

    private String upgradeBack(long owner, int screenId) {
        var trail = navigation.getIfPresent(new Card(owner, screenId));
        return trail != null && trail.pages().contains("ai:upgrades") ? "ai:upgrades" : "ai:plans";
    }

    private void panel(long owner, int screenId, String text, InlineKeyboardMarkup keyboard) {
        if (screenId <= 0) {
            messenger.trySendWithKeyboardOutcome(owner, text, keyboard);
            return;
        }
        Integer replacement = messenger.editMessage(owner, screenId, text, keyboard);
        if (replacement != null) copyNavigation(owner, screenId, replacement);
        if (replacement != null && replacement > 0 && replacement != screenId && sessions != null) {
            UserSession session = sessions.get(owner);
            if (session.panelId() == screenId) session.rememberPanel(replacement);
        }
    }

    private void notice(long owner, int screenId, String text) {
        if (screenId > 0) panel(owner, screenId, text, InlineKeyboardMarkup.builder()
                .keyboardRow(back(owner, "ai:plans")).build());
        else messenger.sendSensitive(owner, text, null);
    }

    private String renewalNotice(long owner) {
        return text(owner, "sub_renewal_window", RecapSubscriptions.RENEWAL_GUARD_MINUTES);
    }

    private String date(long owner, long seconds) {
        return java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
                .withLocale(users.resolveLanguage(owner).getLocale()).withZone(java.time.ZoneOffset.UTC)
                .format(java.time.Instant.ofEpochSecond(seconds));
    }

    private static String displayPlan(String id) {
        return Character.toUpperCase(id.charAt(0)) + id.substring(1);
    }

    private InlineKeyboardRow renewalRow(long owner, RecapSubscriptions.State state) {
        return new InlineKeyboardRow(InlineKeyboardButton.builder()
                .text(text(owner, state.cancelled() ? "sub_resume" : "sub_cancel"))
                .callbackData(renewalAction(state, !state.cancelled())).build());
    }

    boolean subscription(long owner, String data, int screenId) {
        if (subscriptions == null || !passes.recurringEnabled()) {
            if (screenId <= 0 || !"ai:plans".equals(data)) return false;
            panel(owner, screenId, text(owner, "sales_paused"), InlineKeyboardMarkup.builder()
                    .keyboardRow(back(owner, BotSubscriptionCommands.OPEN)).build());
            return true;
        }
        if (data == null || !data.startsWith("ai:")) return false;
        try {
            boolean upgrades = data.equals("ai:upgrades");
            if (upgrades || data.equals("ai:plans")) {
                var plans = subscriptions.plans(owner);
                boolean salesOpen = !plans.isEmpty();
                var rows = new ArrayList<InlineKeyboardRow>();
                var state = subscriptions.state(owner);
                var balance = state != null ? subscriptions.balance(owner) : null;
                boolean afterRefund = upgrades && state == null && salesOpen && subscriptions.exhaustedAfterRefund(owner);
                boolean renewal = state != null && state.renewalImminent();
                boolean canReplace = salesOpen && balance != null && balance.canReplace(state);
                boolean restart = canReplace && balance.exhausted();
                for (var plan : plans) {
                    if (restart) {
                        String key = plan.id().equals(state.plan()) ? "sub_refresh" : "sub_option";
                        rows.add(new InlineKeyboardRow(InlineKeyboardButton.builder()
                                .text(text(owner, key, displayPlan(plan.id()), plan.price(), plan.offeredQuota()))
                                .callbackData(planAction(REPLACE, state, plan)).build()));
                        continue;
                    }
                    if (!canReplace && isUpgrade(state, plan)) continue;
                    if (upgrades && !afterRefund && !isUpgrade(state, plan)) continue;
                    String action;
                    String suffix;
                    if (state == null) {
                        action = "ai:plan:" + plan.id();
                        suffix = "";
                    } else if (plan.id().equals(state.plan()) && plan.price() >= state.paidPrice()) {
                        continue;
                    } else if (plan.price() < state.paidPrice()) {
                        action = "ai:plan:downgrade:" + plan.id();
                        suffix = " · " + text(owner,"sub_switch");
                    } else if (plan.price() == state.paidPrice()) {
                        continue;
                    } else {
                        action = "ai:plan:upgrade:" + plan.id();
                        suffix = " · " + text(owner,"sub_upgrade_action");
                    }
                    rows.add(new InlineKeyboardRow(InlineKeyboardButton.builder()
                        .text(text(owner, "sub_plan_row", plan.id(), plan.price(), plan.offeredQuota(), suffix))
                        .callbackData(action).build()));
                }
                if (upgrades && rows.isEmpty()) {
                    notice(owner, screenId, salesOpen && renewal ? renewalNotice(owner)
                            : text(owner, salesOpen ? "unavailable" : "sales_soon"));
                    return true;
                }
                visit(owner, screenId, data);
                if ((!upgrades || restart) && state != null && !state.changedPlan()) rows.add(renewalRow(owner, state));
                rows.add(helpRow(owner));
                rows.add(back(owner, backAction(owner, screenId, BotKeyboards.SETTINGS_BACK)));
                String heading = salesOpen ? text(owner, "sub_title") : text(owner, "sales_soon");
                if (state != null) {
                    heading = text(owner, "sub_overview", displayPlan(state.plan()), date(owner, state.expires()),
                            balance.remaining(), balance.quota());
                    if (balance.activeUntil() > 0 && balance.activeUntil() != state.expires()) {
                        heading += " " + text(owner, "sub_until", date(owner, balance.activeUntil()));
                    }
                    for (var bucket : balance.previous()) {
                        heading += "\n" + text(owner, "sub_previous", bucket.remaining(), date(owner, bucket.expires()));
                    }
                    if (renewal) heading += "\n" + renewalNotice(owner);
                    if (!salesOpen) heading += "\n" + text(owner, "sales_paused");
                }
                for (var offer : plans) {
                    if (offer.id().equals(state == null ? null : state.plan()) && !restart && offer.price() >= state.paidPrice()) continue;
                    if (upgrades && !afterRefund && !isUpgrade(state, offer)) continue;
                    if (!canReplace && isUpgrade(state, offer)) continue;
                    heading += "\n\n" + displayPlan(offer.id()) + " · " + scheduleText(owner, offer);
                    if ("plus".equals(offer.id())) heading += "\n" + text(owner, "sub_recommended");
                    if ("max".equals(offer.id())) heading += "\n" + text(owner, "sub_value");
                }
                var keyboard = InlineKeyboardMarkup.builder().keyboard(rows).build();
                if (upgrades && screenId <= 0) {
                    // A completed answer stays intact. Bind the filter to the new menu message.
                    visit(owner, messenger.sendWithKeyboardGetId(owner, heading, keyboard), data);
                } else {
                    panel(owner, screenId, heading, keyboard);
                }
                return true;
            }
            if (data.equals("ai:sub:manage")) {
                visit(owner, screenId, data);
                var state = subscriptions.state(owner);
                if (state == null) { notice(owner, screenId, text(owner,"sub_none")); return true; }
                String end=java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withZone(java.time.ZoneOffset.UTC)
                        .format(java.time.Instant.ofEpochSecond(state.expires()));
                String status = text(owner, "sub_status", state.plan(), end);
                if (state.changedPlan()) {
                    panel(owner, screenId, state.cancelled() ? text(owner, "sub_downgrade") : status,
                            InlineKeyboardMarkup.builder().keyboardRow(helpRow(owner))
                        .keyboardRow(back(owner, backAction(owner, screenId, "ai:plans"))).build());
                    return true;
                }
                var keyboard = InlineKeyboardMarkup.builder().keyboardRow(renewalRow(owner, state))
                        .keyboardRow(helpRow(owner))
                        .keyboardRow(back(owner, backAction(owner, screenId, "ai:plans"))).build();
                panel(owner, screenId, status, keyboard);
                return true;
            }
            if (data.startsWith("ai:sub:cancel") || data.startsWith("ai:sub:resume")) {
                var state = subscriptions.state(owner);
                if (state == null) { notice(owner, screenId, text(owner,"sub_none")); return true; }
                boolean cancel = data.startsWith("ai:sub:cancel:");
                if (!data.equals(renewalAction(state, cancel)) || state.changedPlan() || cancel == state.cancelled()
                        || (!cancel && !subscriptions.prepareResume(owner, state.charge()))) {
                    notice(owner, screenId, text(owner,"unavailable"));
                    return true;
                }
                messenger.awaitBotApiSlot(null);
                Boolean ok=client.execute(EditUserStarSubscription.builder().userId(owner)
                        .telegramPaymentChargeId(state.charge()).isCanceled(cancel).build());
                if (Boolean.TRUE.equals(ok) && subscriptions.setCancelled(owner, state.charge(), cancel)) {
                    var updated = subscriptions.state(owner);
                    String result = cancel ? text(owner, "sub_cancelled", date(owner, state.expires()))
                            : text(owner, "sub_resumed");
                    if (updated == null) notice(owner, screenId, result);
                    else panel(owner, screenId, result, InlineKeyboardMarkup.builder()
                            .keyboardRow(renewalRow(owner, updated)).keyboardRow(back(owner, upgradeBack(owner, screenId))).build());
                } else notice(owner, screenId, text(owner,"unavailable"));
                return true;
            }
            if (data.startsWith("ai:plan:") && !passes.recurringSalesOpen()) {
                notice(owner, screenId, text(owner, "sales_soon"));
                return true;
            }
            if (data.startsWith(DOWNGRADE)) {
                var state = subscriptions.state(owner);
                var target = confirmedPlan(owner, data, DOWNGRADE, state);
                if (target == null || !subscriptions.scheduleDowngrade(owner, state, target.id(), target.revision())) {
                    notice(owner, screenId, text(owner, "unavailable"));
                    return true;
                }
                if (stopRenewal(owner, state) && subscriptions.setCancelled(owner, state.charge(), true)) {
                    notice(owner, screenId, text(owner, "sub_downgrade"));
                } else {
                    subscriptions.clearPending(owner, state.charge(), target.id());
                    notice(owner, screenId, text(owner, "unavailable"));
                }
                return true;
            }
            if (data.startsWith("ai:plan:downgrade:")) {
                String targetId=data.substring("ai:plan:downgrade:".length());
                var target=subscriptions.plan(owner, targetId); var state=subscriptions.state(owner);
                if(target==null||state==null) { notice(owner, screenId, text(owner,"unavailable")); return true; }
                var keyboard=InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(
                        InlineKeyboardButton.builder().text(text(owner,"sub_confirm_downgrade",target.id()))
                                .callbackData(planAction(DOWNGRADE, state, target)).build())).keyboardRow(helpRow(owner))
                        .keyboardRow(back(owner, "ai:plans")).build();
                panel(owner, screenId,text(owner,"sub_downgrade_consent",target.id(),"/terms","/paysupport") + "\n" + state.paidPrice() + " ⭐ → " + target.price() + " ⭐ · " + scheduleText(owner, target),keyboard);
                return true;
            }
            if (data.startsWith(UPGRADE) || data.startsWith(REPLACE)) {
                boolean restart = data.startsWith(REPLACE);
                var state = subscriptions.state(owner);
                var target = confirmedPlan(owner, data, restart ? REPLACE : UPGRADE, state);
                if (target == null) {
                    notice(owner, screenId, text(owner,"unavailable"));
                    return true;
                }
                if (state.renewalImminent()) {
                    notice(owner, screenId, renewalNotice(owner));
                    return true;
                }
                String payload = restart ? subscriptions.restart(owner, target, state)
                        : subscriptions.upgrade(owner, target, state);
                var estimate=new RecapSubscriptions.Estimate(target.price(),target.offeredQuota());
                String link=messenger.executeInteractive(CreateInvoiceLink.builder().title(text(owner,"sub_invoice_title"))
                        .description(text(owner,"sub_upgrade_invoice",target.id(),estimate.amount(),estimate.points()))
                        .payload(payload).providerToken("").currency("XTR")
                        .price(new org.telegram.telegrambots.meta.api.objects.payments.LabeledPrice(target.id(),estimate.amount())).subscriptionPeriod(2592000).build(), java.time.Duration.ofSeconds(8));
                var keyboard=InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(
                        InlineKeyboardButton.builder().text(text(owner,restart ? "sub_replace_pay" : "pass_accept",estimate.amount())).url(link).build())).keyboardRow(helpRow(owner))
                        .keyboardRow(back(owner, upgradeBack(owner, screenId))).build();
                long now = java.time.Instant.now().getEpochSecond();
                String consent = restart ? text(owner, "sub_replace", displayPlan(target.id()), estimate.points(),
                        date(owner, now), date(owner, now + 2592000), estimate.amount())
                        : text(owner,"sub_upgrade_consent",target.id(),estimate.amount(),estimate.points(),"/terms","/paysupport");
                panel(owner, screenId, consent + "\n" + scheduleText(owner, target), keyboard);
                return true;
            }
            if (data.startsWith("ai:plan:upgrade:")) {
                String targetId=data.substring("ai:plan:upgrade:".length());
                var target=subscriptions.plan(owner, targetId);
                if(target==null) { notice(owner, screenId, text(owner,"unavailable")); return true; }
                var state = subscriptions.state(owner);
                if (state != null && state.renewalImminent()) {
                    notice(owner, screenId, renewalNotice(owner));
                    return true;
                }
                var estimate = subscriptions.previewUpgrade(owner, state, target);
                var keyboard=InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(
                        InlineKeyboardButton.builder().text(text(owner,"sub_confirm_upgrade",estimate.amount()))
                                .callbackData(planAction(UPGRADE, state, target)).build()))
                        .keyboardRow(helpRow(owner))
                        .keyboardRow(back(owner, upgradeBack(owner, screenId))).build();
                panel(owner, screenId,text(owner,"sub_upgrade_confirm",target.id(),estimate.amount(),estimate.points(),"/terms") + "\n" + scheduleText(owner, target),keyboard);
                return true;
            }
            if (data.startsWith("ai:plan:")) {
                var plan=subscriptions.plan(owner, data.substring("ai:plan:".length()));
                if (plan==null) { notice(owner, screenId, text(owner,"unavailable")); return true; }
                String payload=subscriptions.checkout(owner,plan);
                String link=messenger.executeInteractive(CreateInvoiceLink.builder().title(text(owner,"sub_invoice_title"))
                        .description(text(owner,"sub_invoice",plan.id(),plan.offeredQuota())).payload(payload)
                        .providerToken("").currency("XTR").price(new org.telegram.telegrambots.meta.api.objects.payments.LabeledPrice(
                                plan.id(),plan.price())).subscriptionPeriod(2592000).build(), java.time.Duration.ofSeconds(8));
                var keyboard=InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(
                        InlineKeyboardButton.builder().text(text(owner,"pass_accept",plan.price())).url(link).build())).keyboardRow(helpRow(owner))
                        .keyboardRow(back(owner, "ai:plans")).build();
                panel(owner, screenId,text(owner,"sub_consent",plan.id(),plan.offeredQuota()) + "\n" + scheduleText(owner, plan),keyboard);
                return true;
            }
            return false;
        } catch (Exception failure) {
            notice(owner, screenId, text(owner,"unavailable"));
            return true;
        }
    }

    private boolean stopRenewal(long owner, RecapSubscriptions.State state) {
        if (state.cancelled()) return true;
        try {
            messenger.awaitBotApiSlot(null);
            return Boolean.TRUE.equals(client.execute(EditUserStarSubscription.builder()
                    .userId(owner).telegramPaymentChargeId(state.charge()).isCanceled(true).build()));
        } catch (TelegramApiException failure) {
            // Callers must also discard the local plan change on a transport failure.
            return false;
        }
    }

    private InlineKeyboardRow back(long owner, String action) {
        return new InlineKeyboardRow(InlineKeyboardButton.builder()
                .text(i18n.msg(users.resolveLanguage(owner), "bot.button.back"))
                .callbackData(action).build());
    }

    private String scheduleText(long owner, RecapSubscriptions.Plan plan) {
        return text(owner, "sub_schedules", plan.scheduleLimit());
    }

    private String text(long owner, String key, Object... args) {
        return i18n.msg(users.resolveLanguage(owner), "bot.ai." + key, args);
    }

    void invoice(long owner) {
        var order = passes.invoiceOrder(owner);
        if (order.isEmpty()) return;
        String title = text(owner, "pass_title");
        var invoice = SendInvoice.builder().chatId(Long.toString(owner)).title(title)
                .description(text(owner, "pass_invoice", passes.quota, passes.kb))
                .payload(order.get()).currency("XTR").providerToken("").startParameter("recap")
                .price(LabeledPrice.builder().label(title).amount(passes.price).build()).build();
        try {
            messenger.executeInteractive(invoice, java.time.Duration.ofSeconds(8));
        } catch (TelegramApiException failure) {
            messenger.sendSensitive(owner, text(owner, "unavailable"), null);
        }
    }

    static InlineKeyboardRow helpRow(String terms, String support) {
        return new InlineKeyboardRow(
                InlineKeyboardButton.builder().text(terms).callbackData("billing:terms").build(),
                InlineKeyboardButton.builder().text(support).callbackData("billing:support").build());
    }

    private InlineKeyboardRow helpRow(long owner) {
        return helpRow(text(owner, "terms_button"), text(owner, "support_button"));
    }

    boolean support(long owner, String command) {
        return support(owner, command, 0);
    }

    private void supportPanel(long owner, int screenId, String text, InlineKeyboardMarkup keyboard) {
        if (screenId > 0) panel(owner, screenId, text, keyboard);
        else messenger.sendSensitive(owner, text, keyboard);
    }

    boolean support(long owner, String command, int screenId) {
        if (!"/terms".equals(command) && !"/paysupport".equals(command)) return false;
        visit(owner, screenId, "/terms".equals(command) ? "billing:terms" : "billing:support");
        String back = screenId <= 0 ? "billing:back" : backAction(owner, screenId,
                passes.recurringEnabled() ? "ai:plans" : passes.enabled() ? "ai:pass" : BotKeyboards.SETTINGS_BACK);
        if ("/terms".equals(command)) {
            var keyboard = InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                            .text(text(owner, "support_button")).callbackData("billing:support").build()))
                    .keyboardRow(back(owner, back)).build();
            // The legacy, one-time pass has no automatic renewal or points.
            String plan = passes.price > 0 && !passes.recurringEnabled()
                    ? text(owner, "pass_offer", passes.price, passes.quota, passes.kb, passes.providerNames(),
                            "/terms", "/paysupport")
                    : text(owner, "subscription_terms");
            String body = plan + "\n\n" + text(owner, "service_conditions");
            if (screenId <= 0) {
                int id = messenger.sendAiStatusGetId(owner, body, keyboard);
                if (id > 0) {
                    navigation.put(new Card(owner, id), new Trail(List.of("billing:back", "billing:terms"), null));
                }
            } else {
                supportPanel(owner, screenId, body, keyboard);
            }
            return true;
        }
        var keyboard = InlineKeyboardMarkup.builder().keyboardRow(back(owner, back)).build();
        supportPanel(owner, screenId, i18n.msg(users.resolveLanguage(owner), "bot.feedback.reply"), keyboard);
        return true;
    }

    // Synchronous persistence before advancing the Telegram offset. Never drop a paid
    // receipt because the ordinary chat queue is full or the buyer is throttled.
    @Autowired private OwnerAlerts ownerAlerts;

    boolean handle(Update update) {
        var query = update.getPreCheckoutQuery();
        if (query != null) {
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
            long owner = query.getFrom().getId();
            boolean ok = !gate.isBlocked(owner) && (query.getInvoicePayload()!=null && query.getInvoicePayload().startsWith("rs.")
                    ? passes.approveSubscription(owner,query.getInvoicePayload(),query.getId(),query.getCurrency(),query.getTotalAmount())
                    : passes.approve(owner, query.getInvoicePayload(),query.getId(), query.getCurrency(), query.getTotalAmount()));
            var answer = AnswerPreCheckoutQuery.builder().preCheckoutQueryId(query.getId()).ok(ok);
            if (!ok) answer.errorMessage(text(owner, "pass_rejected"));
            try {
                long remaining = deadline - System.nanoTime();
                if (remaining > 0) messenger.executeInteractive(answer.build(), java.time.Duration.ofNanos(remaining));
            } catch (TelegramApiException ignored) {
                // Telegram expires unanswered checkouts. Never grant access here.
            }
            return true;
        }
        var message = update.getMessage();
        if (message == null) return false;
        var payment = message.getSuccessfulPayment();
        var refund = message.getRefundedPayment();
        if (payment == null && refund == null) return false;
        if (message.getChat() == null || !"private".equals(message.getChat().getType())) return true;
        long user = message.getChatId();
        boolean changed;
        boolean review = false;
        try {
            if (payment != null && payment.getInvoicePayload() != null && payment.getInvoicePayload().startsWith("rs.")) {
                var result = passes.settle(user, payment.getInvoicePayload(), payment.getCurrency(),
                        payment.getTotalAmount(), payment.getTelegramPaymentChargeId(),
                        payment.getSubscriptionExpirationDate(), Boolean.TRUE.equals(payment.getIsRecurring()),
                        Boolean.TRUE.equals(payment.getIsFirstRecurring()));
                changed = result == RecapPasses.Settlement.APPLIED;
                review = result == RecapPasses.Settlement.REVIEW;
            } else {
                changed = payment != null
                    ? passes.record(user, payment.getInvoicePayload(), payment.getCurrency(), payment.getTotalAmount(),
                            payment.getTelegramPaymentChargeId(), false)
                    : (refund.getInvoicePayload()!=null && refund.getInvoicePayload().startsWith("rs.")
                        ? passes.refundSubscription(user,refund.getInvoicePayload(),refund.getCurrency(),refund.getTotalAmount(),refund.getTelegramPaymentChargeId())
                        : passes.record(user, refund.getInvoicePayload(), refund.getCurrency(), refund.getTotalAmount(),
                            refund.getTelegramPaymentChargeId(), true));
            }
        } catch (RuntimeException failure) {
            if (payment != null && ownerAlerts != null) ownerAlerts.failed(user, OwnerAlerts.Fault.PAYMENT);
            throw failure;
        }
        if (review) {
            if (ownerAlerts != null) ownerAlerts.failed(user, OwnerAlerts.Fault.PAYMENT);
            messenger.sendSensitive(user, text(user, "sub_payment_review", "/paysupport"), null);
        }
        if (changed) {
            if (payment != null && ownerAlerts != null) {
                ownerAlerts.paid(user, payment.getTelegramPaymentChargeId());
            }
            String notice = payment == null ? text(user, "pass_refund")
                    : passes.queuedUntil(user).map(end -> text(user, "pass_queued", end))
                            .orElseGet(() -> text(user, "pass_paid"));
            messenger.sendSensitive(user, notice, null);
        }
        return true;
    }
    private static int retryAfter(TelegramApiException failure) {
        if (failure instanceof TelegramApiRequestException rejected
                && Integer.valueOf(429).equals(rejected.getErrorCode()) && rejected.getParameters() != null) {
            Integer seconds = rejected.getParameters().getRetryAfter();
            if (seconds != null && seconds > 0) return seconds;
        }
        return 0;
    }

    @Scheduled(fixedDelay = 5_000)
    void cancelUpgradedRenewals() {
        if (subscriptions == null) return;
        for (var cancellation : subscriptions.claimRenewalCancellations()) {
            try {
                messenger.awaitBotApiSlot(null);
                if (Boolean.TRUE.equals(client.execute(EditUserStarSubscription.builder()
                        .userId(cancellation.owner()).telegramPaymentChargeId(cancellation.charge())
                        .isCanceled(true).build()))) {
                    subscriptions.renewalCancelled(cancellation);
                }
            } catch (TelegramApiException failure) {
                int delay = retryAfter(failure);
                if (delay > 0) subscriptions.deferCancellation(cancellation, delay);
            }
        }
    }

    @Scheduled(fixedDelay = 30_000)
    void refundApprovedPayments() {
        for (var payment : passes.claimPaymentRefunds()) {
            try {
                messenger.awaitBotApiSlot(null);
                try {
                    if (!Boolean.TRUE.equals(client.execute(RefundStarPayment.builder()
                            .userId(payment.owner()).telegramPaymentChargeId(payment.charge()).build()))) continue;
                } catch (TelegramApiRequestException rejected) {
                    // The previous request may have settled while its response was lost.
                    // Accept only Telegram's explicit terminal result for this charge.
                    if (!Integer.valueOf(400).equals(rejected.getErrorCode())
                            || !"Bad Request: CHARGE_ALREADY_REFUNDED".equals(rejected.getApiResponse())) throw rejected;
                }
                boolean changed = payment.legacy()
                        ? passes.record(payment.owner(), payment.payload(), "XTR", payment.price(), payment.charge(), true)
                        : passes.refundSubscription(payment.owner(), payment.payload(), "XTR", payment.price(), payment.charge());
                if (changed) {
                    messenger.sendSensitive(payment.owner(), text(payment.owner(), "pass_refund"), null);
                }
            } catch (TelegramApiException failure) {
                int delay = retryAfter(failure);
                if (delay > 0) passes.deferPaymentRefund(payment, delay);
            }
        }
    }

}
