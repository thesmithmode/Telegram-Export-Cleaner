package com.tcleaner.bot;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tcleaner.dashboard.dto.FeedbackRequest;
import com.tcleaner.dashboard.service.FeedbackService;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

@Component
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
class SupportDialog {
    private record Prompt(long actor, int message) {}
    private record Target(long owner, Integer report) {}
    private record Draft(Target target, String text) {}
    private final Cache<Prompt,Target> prompts = Caffeine.newBuilder()
            .maximumSize(2000).expireAfterWrite(Duration.ofMinutes(20)).build();
    private final Cache<String,Draft> drafts = Caffeine.newBuilder()
            .maximumSize(500).expireAfterWrite(Duration.ofMinutes(20)).build();
    private final SupportMessages messages;
    private final BotMessenger bot;
    private final FeedbackService feedback;
    private final BotUserUpserter users;
    private final BotI18n i18n;
    private final long admin;

    SupportDialog(SupportMessages messages, BotMessenger bot, FeedbackService feedback, BotUserUpserter users,
                  BotI18n i18n, @Value("${dashboard.auth.admin.telegram-id:0}") long admin) {
        this.messages = messages;
        this.bot = bot;
        this.feedback = feedback;
        this.users = users;
        this.i18n = i18n;
        this.admin = admin;
    }

    // ExportBot verifies the private chat and actor before dispatching here.
    boolean action(long actor, int message, String data) {
        if (data == null || !(data.startsWith("contact:") || data.startsWith("billing:reply:"))) return false;
        if ("contact:reply".equals(data) && actor != admin) {
            prompt(actor, new Target(actor, null));
        } else if (actor == admin && admin > 0) {
            try {
                if (data.startsWith("contact:write:") || data.startsWith("billing:reply:")) {
                    prompt(actor, new Target(Long.parseLong(data.substring(data.lastIndexOf(':') + 1)),
                            data.startsWith("contact:write:") ? message : null));
                } else {
                    confirm(message, data);
                }
            } catch (RuntimeException error) {
                bot.sendSensitive(admin, "Не удалось выполнить действие. Проверьте историю переписки.", null);
            }
        }
        return true;
    }

    private void prompt(long actor, Target target) {
        String text = actor == admin
                ? "Ответьте на это сообщение. Получатель — " + messages.recipient(target.owner())
                : i18n.msg(users.resolveLanguage(actor), "bot.feedback.reply");
        int id = bot.askSensitiveReply(actor, text);
        if (id > 0) prompts.put(new Prompt(actor, id), target);
    }

    boolean reply(long actor, Message message) {
        if (!message.hasText() || message.getReplyToMessage() == null) return false;
        Prompt key = new Prompt(actor, message.getReplyToMessage().getMessageId());
        Target target = prompts.asMap().remove(key);
        if (target == null) return false;
        String text = message.getText();
        if (text.isBlank() || text.length() > (actor == admin ? 4096 : FeedbackRequest.MAX_LENGTH)) {
            prompt(actor, target);
        } else if (actor == admin) {
            String token = UUID.randomUUID().toString();
            String title = "Отправить сообщение? " + messages.recipient(target.owner());
            String preview = title + "\n\n" + text;
            if (preview.length() > 4096) {
                if (!bot.sendSensitive(admin, text, null)) return true;
                preview = title;
            }
            drafts.put(token, new Draft(target, text));
            var buttons = InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(button("Отправить", "send", token)))
                    .keyboardRow(new InlineKeyboardRow(button("Изменить", "edit", token),
                            button("Отмена", "cancel", token))).build();
            if (!bot.sendSensitive(admin, preview, buttons)) drafts.invalidate(token);
        } else {
            String result = ExportBotCommandHandler.feedbackStatus(feedback.submit(actor, text));
            bot.sendSensitive(actor, i18n.msg(users.resolveLanguage(actor), "bot.feedback." + result), null);
        }
        return true;
    }

    private static InlineKeyboardButton button(String label, String action, String token) {
        return InlineKeyboardButton.builder().text(label).callbackData("contact:" + action + ":" + token).build();
    }

    private void confirm(int panel, String data) {
        String[] parts = data.split(":", 3);
        if (parts.length != 3) return;
        Draft draft = drafts.asMap().remove(parts[2]);
        if (draft == null) {
            bot.sendSensitive(admin, "Черновик устарел или уже обработан.", null);
            return;
        }
        Target target = draft.target();
        String status;
        if ("send".equals(parts[1])) {
            String result = messages.send(target.owner(), UUID.fromString(parts[2]), draft.text(),
                    target.report() == null ? "telegram" : "incident", target.report());
            status = switch (result) {
                case "SENT" -> "Сообщение отправлено";
                case "UNREACHABLE" -> "Пользователь недоступен для бота";
                case "REJECTED" -> "Telegram отклонил сообщение";
                default -> "Нет подтверждения отправки. Проверьте переписку";
            };
        } else {
            status = "Отправка отменена";
            if ("edit".equals(parts[1])) prompt(admin, target);
        }
        String receipt = status + " · ID " + target.owner();
        if (!bot.tryEditSensitiveText(admin, panel, receipt, null)) bot.sendSensitive(admin, receipt, null);
    }
}
