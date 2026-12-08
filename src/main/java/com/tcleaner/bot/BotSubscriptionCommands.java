package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.Chat;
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
        if (!"/subscribe".equals(command[0])) {
            return false;
        }
        User owner = message.getFrom();
        BotLanguage lang = i18n.resolveLanguage(users.getLanguage(owner.getId()).orElse(null));
        String[] args = command.length == 2 ? command[1].split("\\s+") : new String[0];
        String result = args.length == 3 ? create(owner, args) : "bot.subscription.usage";
        messenger.send(message.getChatId(), i18n.msg(lang, result));
        return true;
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
