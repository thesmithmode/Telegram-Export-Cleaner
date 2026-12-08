package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.time.Instant;
import java.util.NoSuchElementException;

@Component
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
class BotSubscriptionCommands {

    private final SubscriptionService subscriptions;
    private final ChatUpserter chats;
    private final BotUserUpserter users;
    private final ChatEligibilityService eligibility;
    private final BotMessenger messenger;
    private final BotI18n i18n;

    BotSubscriptionCommands(SubscriptionService subscriptions, ChatUpserter chats,
                            BotUserUpserter users, ChatEligibilityService eligibility,
                            BotMessenger messenger, BotI18n i18n) {
        this.subscriptions = subscriptions;
        this.chats = chats;
        this.users = users;
        this.eligibility = eligibility;
        this.messenger = messenger;
        this.i18n = i18n;
    }

    boolean handle(Message message) {
        if (!message.hasText()) {
            return false;
        }
        String[] command = message.getText().strip().split("\\s+", 2);
        if (!"/subscribe".equals(command[0]) && !"/subscriptions".equals(command[0])) {
            return false;
        }
        User owner = message.getFrom();
        BotLanguage lang = i18n.resolveLanguage(users.getLanguage(owner.getId()).orElse(null));
        String[] args = command.length == 2 ? command[1].split("\\s+") : new String[0];
        if ("/subscriptions".equals(command[0])) {
            manage(message.getChatId(), owner.getId(), lang, args);
            return true;
        }
        String result = args.length == 3 ? create(owner, args) : "bot.subscription.usage";
        messenger.send(message.getChatId(), i18n.msg(lang, result));
        return true;
    }

    private void manage(long chatId, long owner, BotLanguage lang, String[] args) {
        if (args.length == 0) {
            messenger.send(chatId, i18n.msg(lang, "bot.subscription.manage_usage"));
            subscriptions.listForUser(owner).stream()
                    .filter(subscription -> subscription.getStatus() != SubscriptionStatus.ARCHIVED)
                    .forEach(subscription -> sendDetails(chatId, lang, subscription));
            return;
        }
        try {
            switch (args[0]) {
                case "show", "pause", "resume", "delete" -> {
                    if (args.length != 2) {
                        throw new IllegalArgumentException();
                    }
                    var subscription = subscriptions.findOwned(owner, Long.parseLong(args[1])).orElseThrow();
                    applyAction(chatId, lang, args[0], subscription);
                }
                case "edit" -> {
                    if (args.length != 4) {
                        throw new IllegalArgumentException();
                    }
                    var subscription = subscriptions.updateSchedule(owner, Long.parseLong(args[1]),
                            Integer.parseInt(args[2]), args[3]);
                    sendDetails(chatId, lang, subscription);
                }
                default -> throw new IllegalArgumentException();
            }
        } catch (NoSuchElementException ex) {
            messenger.send(chatId, i18n.msg(lang, "bot.subscription.not_found"));
        } catch (IllegalArgumentException ex) {
            messenger.send(chatId, i18n.msg(lang, "bot.subscription.manage_usage"));
        } catch (IllegalStateException | DataIntegrityViolationException ex) {
            messenger.send(chatId, i18n.msg(lang, "bot.subscription.conflict"));
        }
    }

    private void applyAction(long chatId, BotLanguage lang, String action, ChatSubscription subscription) {
        long id = subscription.getId();
        switch (action) {
            case "show" -> sendDetails(chatId, lang, subscription);
            case "pause" -> {
                if (subscription.getStatus() == SubscriptionStatus.ARCHIVED) {
                    throw new NoSuchElementException();
                }
                sendDetails(chatId, lang, subscriptions.pause(id));
            }
            case "resume" -> sendDetails(chatId, lang, subscriptions.resume(id));
            case "delete" -> {
                subscriptions.delete(id);
                messenger.send(chatId, i18n.msg(lang, "bot.subscription.deleted"));
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private void sendDetails(long chatId, BotLanguage lang, ChatSubscription subscription) {
        messenger.send(chatId, i18n.msg(lang, "bot.subscription.details",
                subscription.getId().toString(), subscription.getChatRefId().toString(),
                subscription.getPeriodHours(), subscription.getDesiredTimeMsk(), subscription.getStatus()));
    }

    private String create(User owner, String[] args) {
        String input = args[0];
        var target = eligibility.check(input, BotInputParser.extractUsername(input),
                BotInputParser.extractTopicId(input));
        if (!target.eligible()) {
            return "bot.error." + target.errorCode();
        }
        ChatFullInfo chatInfo = messenger.getChatInfo(target.displayName());
        if (chatInfo != null && !ExportBotCommandHandler.isExportableChat(chatInfo)) {
            return "bot.error.private_chat_forbidden";
        }

        try {
            int period = Integer.parseInt(args[1]);
            Instant now = Instant.now();
            users.upsert(owner.getId(), owner.getUserName(), QueueDisplayBuilder.displayName(owner), now);
            Chat chat = chats.upsert(target.canonicalIdentifier(), input, target.topicId(),
                    chatInfo == null ? null : chatInfo.getTitle(), now);
            subscriptions.create(owner.getId(), chat.getId(), period, args[2], null);
            return "bot.subscription.created";
        } catch (IllegalArgumentException ex) {
            return "bot.subscription.usage";
        } catch (IllegalStateException | DataIntegrityViolationException ex) {
            return "bot.subscription.conflict";
        }
    }
}
