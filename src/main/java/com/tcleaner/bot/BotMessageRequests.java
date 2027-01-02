package com.tcleaner.bot;

import org.telegram.telegrambots.meta.api.methods.commands.SetMyCommands;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.groupadministration.GetChat;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.commands.BotCommand;
import org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeChat;
import org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeDefault;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.util.List;

final class BotMessageRequests {
    private BotMessageRequests() {
    }

    static org.telegram.telegrambots.meta.api.methods.menubutton.SetChatMenuButton resetMenu() {
        return org.telegram.telegrambots.meta.api.methods.menubutton.SetChatMenuButton.builder()
                .menuButton(new org.telegram.telegrambots.meta.api.objects.menubutton.MenuButtonCommands()).build();
    }

    static AnswerCallbackQuery callback(String id) {
        return AnswerCallbackQuery.builder().callbackQueryId(id).build();
    }

    static GetChat chat(String id) {
        return GetChat.builder().chatId(id).build();
    }

    static EditMessageText edit(long chatId, int messageId, String text, InlineKeyboardMarkup keyboard) {
        var builder = EditMessageText.builder()
                .disableWebPagePreview(true)
                .chatId(String.valueOf(chatId))
                .messageId(messageId)
                .text(text);
        if (keyboard != null) {
            builder.replyMarkup(keyboard);
        }
        return builder.build();
    }
    static SetMyCommands commands(
            List<BotCommand> commands, String languageCode) {
        var builder = SetMyCommands.builder()
                .commands(commands)
                .scope(new BotCommandScopeDefault());
        if (languageCode != null && !languageCode.isBlank()) {
            builder.languageCode(languageCode);
        }
        return builder.build();
    }

    static SetMyCommands chatCommands(
            long chatId, List<BotCommand> commands) {
        return SetMyCommands.builder()
                .commands(commands)
                .scope(new BotCommandScopeChat(Long.toString(chatId)))
                .build();
    }
}
