package com.tcleaner.bot;

import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.api.methods.invoices.SendInvoice;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.payments.LabeledPrice;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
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

    BotStars(TelegramClient client, RecapPasses passes, BotI18n i18n, BotUserUpserter users,
             BotMessenger messenger, BotSecurityGate gate) {
        this.client = client;
        this.passes = passes;
        this.i18n = i18n;
        this.users = users;
        this.messenger = messenger;
        this.gate = gate;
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
            client.execute(invoice);
        } catch (TelegramApiException failure) {
            messenger.sendSensitive(owner, text(owner, "unavailable"), null);
        }
    }

    boolean support(long owner, String command) {
        if (!("/paysupport".equals(command) || "/terms".equals(command)) || passes.support.isBlank()) return false;
        messenger.sendSensitive(owner, text(owner, "pass_support", passes.support, passes.terms), null);
        return true;
    }

    // Synchronous persistence before advancing the Telegram offset. Never drop a paid
    // receipt because the ordinary chat queue is full or the buyer is throttled.
    boolean handle(Update update) {
        var query = update.getPreCheckoutQuery();
        if (query != null) {
            long owner = query.getFrom().getId();
            boolean ok = !gate.isBlocked(owner) && passes.approve(owner, query.getInvoicePayload(),
                    query.getId(), query.getCurrency(), query.getTotalAmount());
            var answer = AnswerPreCheckoutQuery.builder().preCheckoutQueryId(query.getId()).ok(ok);
            if (!ok) answer.errorMessage(text(owner, "pass_rejected"));
            try {
                client.execute(answer.build());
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
        boolean changed = payment != null
                ? passes.record(user, payment.getInvoicePayload(), payment.getCurrency(), payment.getTotalAmount(),
                        payment.getTelegramPaymentChargeId(), false)
                : passes.record(user, refund.getInvoicePayload(), refund.getCurrency(), refund.getTotalAmount(),
                        refund.getTelegramPaymentChargeId(), true);
        if (changed) {
            String notice = payment == null ? text(user, "pass_refund")
                    : passes.queuedUntil(user).map(end -> text(user, "pass_queued", end))
                            .orElseGet(() -> text(user, "pass_paid"));
            messenger.sendSensitive(user, notice, null);
        }
        return true;
    }
}
