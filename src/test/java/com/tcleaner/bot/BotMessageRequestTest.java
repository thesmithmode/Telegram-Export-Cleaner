package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BotMessageRequestTest {
    @Test
    void resetMenuTargetsTheDefaultChatMenu() {
        var request = BotMessageRequests.resetMenu();
        assertThat(request.getChatId()).isNull();
        assertThat(request.getMenuButton()).isInstanceOf(
                org.telegram.telegrambots.meta.api.objects.menubutton.MenuButtonCommands.class);
    }
    @Test
    void preparesCallbackAndChatLookupsWithoutChangingIdentifiers() {
        assertThat(BotMessageRequests.callback("unique_callback_456").getCallbackQueryId())
                .isEqualTo("unique_callback_456");
        assertThat(BotMessageRequests.callback("").getCallbackQueryId()).isEmpty();
        assertThat(BotMessageRequests.chat("@public_chat").getChatId()).isEqualTo("@public_chat");
    }
    @Test
    void preparesChatAndUnchangedText() {
        var request = BotMessenger.buildMessage(98765L, "Важное сообщение **с форматированием**").build();
        assertThat(request.getChatId()).isEqualTo("98765");
        assertThat(request.getText()).isEqualTo("Важное сообщение **с форматированием**");
        assertThat(request.getDisableWebPagePreview()).isTrue();
        var send = BotMessenger.buildMessage(99L, "payload").build();
        assertThat(send.getChatId()).isEqualTo("99");
        assertThat(send.getText()).isEqualTo("payload");
    }

    @Test
    void attachesTheProvidedKeyboard() {
        var keyboard = InlineKeyboardMarkup.builder().keyboard(List.of()).build();
        var request = BotMessenger.buildMessage(12345L, "Text").replyMarkup(keyboard).build();
        assertThat(request.getReplyMarkup()).isSameAs(keyboard);
        assertThat(BotMessenger.buildMessage(12345L, "Text").replyMarkup(null).build().getReplyMarkup()).isNull();
    }
    @Test
    void preparesEditWithIdsTextAndKeyboard() {
        var keyboard = InlineKeyboardMarkup.builder().keyboard(List.of()).build();
        var request = BotMessageRequests.edit(54321L, 777, "Новый текст сообщения", keyboard);
        assertThat(request.getChatId()).isEqualTo("54321");
        assertThat(request.getMessageId()).isEqualTo(777);
        assertThat(request.getText()).isEqualTo("Новый текст сообщения");
        assertThat(request.getReplyMarkup()).isSameAs(keyboard);
        assertThat(request.getDisableWebPagePreview()).isTrue();
        assertThat(BotMessageRequests.edit(12345L, 999, "Text", null).getReplyMarkup()).isNull();
    }
    @Test
    void preparesPrivateAnswerAsPlainText() {
        var controls = InlineKeyboardMarkup.builder().keyboard(List.of()).build();
        var request = BotMessageRequests.edit(42, 31, "answer <a>", controls);
        assertThat(request.getChatId()).isEqualTo("42");
        assertThat(request.getMessageId()).isEqualTo(31);
        assertThat(request.getText()).isEqualTo("answer <a>");
        assertThat(request.getReplyMarkup()).isSameAs(controls);
        assertThat(request.getParseMode()).isNull();
    }
    @Test
    void preparesDefaultAndChatScopedCommands() {
        var command = new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("/start", "Auswahl");
        var commands = List.of(command);
        assertThat(BotMessageRequests.commands(commands, "  ").getLanguageCode()).isNull();
        assertThat(BotMessageRequests.commands(commands, "ru").getLanguageCode()).isEqualTo("ru");
        var chat = BotMessageRequests.chatCommands(42L, commands);
        assertThat(chat.getLanguageCode()).isNull();
        assertThat(chat.getScope()).isEqualTo(
                new org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeChat("42"));
        assertThat(chat.getCommands()).isEqualTo(commands);
    }
}
