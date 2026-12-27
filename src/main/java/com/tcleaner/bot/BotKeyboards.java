package com.tcleaner.bot;

import com.tcleaner.ai.AiVault;
import com.tcleaner.core.BotLanguage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Билдеры InlineKeyboardMarkup для Telegram-бота. Выделено из ExportBot
 * (God class). Зависит только от {@link BotI18n} (тексты кнопок) и от
 * package-private CB_* констант в {@link ExportBot}.
 */
@Component
public class BotKeyboards {
    public static final int CONFIRMATION_CARD_SIZE = 20;

    static final String SETTINGS_LINKS_ENABLE = "settings:links:on";
    static final String SETTINGS_LINKS_DISABLE = "settings:links:off";
    static final String FEEDBACK = "feedback:write";
    static final String NEW_EXPORT = "export:new";
    static final String RANGE_AGAIN = "range_again:";
    static final String RETRY_EXPORT = "retry_export";
    static final String KEEP_TARGET = "keep_target";
    static final String CHANGE_TARGET = "change_target";
    static final String KEEP_FROM = "keep_from";
    static final String CANCEL_REMINDER = "cancel_reminder:";
    static final String SETTINGS_BACK = "settings:back";

    static boolean isRangeAction(String action) {
        return switch (action) {
            case RETRY_EXPORT, KEEP_FROM, CHANGE_TARGET, KEEP_TARGET, ExportBot.CB_EXPORT_ALL, ExportBot.CB_DATE_RANGE, ExportBot.CB_FROM_START, ExportBot.CB_TO_TODAY,
                    ExportBot.CB_LAST_24H, ExportBot.CB_LAST_3D, ExportBot.CB_LAST_7D, ExportBot.CB_LAST_30D,
                    ExportBot.CB_BACK_TO_MAIN, ExportBot.CB_BACK_TO_DATE_CHOICE, ExportBot.CB_BACK_TO_FROM_DATE -> true;
            default -> false;
        };
    }

    InlineKeyboardMarkup rangeKeyboard(BotLanguage lang, UserSession session, boolean locked) {
        var keyboard = switch (session.getState()) {
            case AWAITING_DATE_CHOICE -> dateChoiceKeyboard(lang);
            case AWAITING_FROM_DATE -> fromDateKeyboard(lang, session.getFromDate());
            case AWAITING_TO_DATE -> toDateKeyboard(lang);
            case AWAITING_RETRY -> InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(button(lang, "bot.ai.retry", RETRY_EXPORT)))
                    .keyboardRow(new InlineKeyboardRow(
                            button(lang, "bot.button.back", ExportBot.CB_BACK_TO_DATE_CHOICE),
                            button(lang, "bot.button.main_menu", ExportBot.CB_BACK_TO_MAIN)))
                    .build();
            case IDLE, AWAITING_TARGET -> throw new IllegalStateException("No active export prompt");
        };
        keyboard.getKeyboard().forEach(row -> row.forEach(button -> {
            String action = button.getCallbackData();
            if (locked && (ExportBot.CB_EXPORT_ALL.equals(action) || ExportBot.CB_LAST_30D.equals(action) || ExportBot.CB_FROM_START.equals(action))) {
                button.setText("🔒 " + button.getText().replaceFirst("^(📦|⏮️?)\\s*", ""));
            }
            button.setCallbackData(session.bind(action));
        }));
        return keyboard;
    }

    private final BotI18n i18n;
    private final BooleanSupplier aiEnabled;
    @Autowired private RecapPasses passes;

    public BotKeyboards(BotI18n i18n) {
        this(i18n, () -> false);
    }

    @Autowired
    public BotKeyboards(BotI18n i18n, AiVault vault) {
        this(i18n, vault::enabled);
    }

    private BotKeyboards(BotI18n i18n, BooleanSupplier aiEnabled) {
        this.i18n = i18n;
        this.aiEnabled = aiEnabled;
    }

    public InlineKeyboardMarkup dateChoiceKeyboard(BotLanguage lang) {
        return InlineKeyboardMarkup.builder()
                .keyboardRow(new InlineKeyboardRow(button(lang, "bot.button.export_all", ExportBot.CB_EXPORT_ALL)))
                .keyboardRow(new InlineKeyboardRow(
                        button(lang, "bot.button.last_24h", ExportBot.CB_LAST_24H),
                        button(lang, "bot.button.last_3d", ExportBot.CB_LAST_3D)))
                .keyboardRow(new InlineKeyboardRow(
                        button(lang, "bot.button.last_7d", ExportBot.CB_LAST_7D),
                        button(lang, "bot.button.last_30d", ExportBot.CB_LAST_30D)))
                .keyboardRow(new InlineKeyboardRow(button(lang, "bot.button.date_range", ExportBot.CB_DATE_RANGE)))
                .keyboardRow(new InlineKeyboardRow(button(lang, "bot.button.back", CHANGE_TARGET),
                        button(lang, "bot.button.main_menu", ExportBot.CB_BACK_TO_MAIN)))
                .build();
    }

    public InlineKeyboardMarkup fromDateKeyboard(BotLanguage lang) {
        return fromDateKeyboard(lang, null);
    }

    private InlineKeyboardMarkup fromDateKeyboard(BotLanguage lang, String previous) {
        var markup = InlineKeyboardMarkup.builder();
        if (previous != null) {
            var date = java.time.LocalDateTime.parse(previous).toLocalDate();
            markup.keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                    .text(i18n.msg(lang, "bot.date.from", date.format(BotInputParser.dateFormat())))
                    .callbackData(KEEP_FROM).build()));
        }
        return markup.keyboardRow(new InlineKeyboardRow(button(lang, "bot.button.from_start", ExportBot.CB_FROM_START)))
                .keyboardRow(new InlineKeyboardRow(button(lang, "bot.button.back", ExportBot.CB_BACK_TO_DATE_CHOICE),
                        button(lang, "bot.button.main_menu", ExportBot.CB_BACK_TO_MAIN)))
                .build();
    }

    public InlineKeyboardMarkup toDateKeyboard(BotLanguage lang) {
        return InlineKeyboardMarkup.builder()
                .keyboardRow(new InlineKeyboardRow(button(lang, "bot.button.to_today", ExportBot.CB_TO_TODAY)))
                .keyboardRow(new InlineKeyboardRow(button(lang, "bot.button.back", ExportBot.CB_BACK_TO_FROM_DATE),
                        button(lang, "bot.button.main_menu", ExportBot.CB_BACK_TO_MAIN)))
                .build();
    }

    public InlineKeyboardMarkup settingsKeyboard(BotLanguage lang, boolean preserveLinks) {
        var markup = InlineKeyboardMarkup.builder()
                .keyboardRow(new InlineKeyboardRow(button(lang,
                        preserveLinks ? "bot.settings.links_on" : "bot.settings.links_off",
                        preserveLinks ? SETTINGS_LINKS_DISABLE : SETTINGS_LINKS_ENABLE)))
                .keyboardRow(new InlineKeyboardRow(
                        button(lang, "bot.settings.change_language", ExportBot.CB_SETTINGS_LANGUAGE)));
        if (passes != null && passes.enabled()) {
            markup.keyboardRow(new InlineKeyboardRow(button(lang, passes.recurringEnabled() ? "bot.ai.profile" : "bot.ai.pass_title", "ai:pass")));
        }
        if (aiEnabled.getAsBoolean()) {
            markup.keyboardRow(new InlineKeyboardRow(button(lang, "bot.ai.keys_title", "ai:keys")));
        }
        return markup.keyboardRow(new InlineKeyboardRow(
                button(lang, "bot.button.back", SETTINGS_BACK))).build();
    }

    InlineKeyboardMarkup targetKeyboard(BotLanguage lang, UserSession session) {
        var keyboard = InlineKeyboardMarkup.builder();
        if (session.getState() == UserSession.State.AWAITING_TARGET && session.getChatDisplay() != null) {
            keyboard.keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                    .text(session.getChatDisplay()).callbackData(session.bind(KEEP_TARGET)).build()));
        }
        return keyboard.keyboardRow(new InlineKeyboardRow(
                button(lang, "bot.button.main_menu", session.bind(ExportBot.CB_BACK_TO_MAIN)))).build();
    }

    InlineKeyboardMarkup activeExportKeyboard(BotLanguage lang, String taskId) {
        return InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(
                button(lang, "bot.button.cancel_export", CANCEL_REMINDER + taskId))).build();
    }

    InlineKeyboardMarkup premiumKeyboard(BotLanguage lang, UserSession session, boolean recurring) {
        return InlineKeyboardMarkup.builder()
                .keyboardRow(new InlineKeyboardRow(planButton(lang, recurring)))
                .keyboardRow(new InlineKeyboardRow(button(lang, "bot.button.last_7d", session.bind(ExportBot.CB_LAST_7D))))
                .keyboardRow(new InlineKeyboardRow(
                        button(lang, "bot.button.back", session.bind(ExportBot.CB_BACK_TO_DATE_CHOICE)),
                        button(lang, "bot.button.main_menu", session.bind(ExportBot.CB_BACK_TO_MAIN))))
                .build();
    }

    boolean recurringSalesOpen() {
        return passes != null && passes.recurringSalesOpen();
    }

    private InlineKeyboardButton planButton(BotLanguage lang, boolean recurring) {
        if (recurring) return button(lang, "bot.ai.tariffs", "ai:plans");
        if (passes != null && passes.salesOpen()) return button(lang, "bot.ai.pass_title", "ai:pass");
        return button(lang, "bot.ai.support_button", "billing:support");
    }

    boolean canShowPlans() {
        return passes != null && passes.recurringEnabled();
    }

    public InlineKeyboardMarkup mainMenuKeyboard(BotLanguage lang) {
        var menu = InlineKeyboardMarkup.builder();
        if (canShowPlans()) {
            // Existing subscribers still need access to renewal management while sales are paused.
            menu.keyboardRow(new InlineKeyboardRow(button(lang, "bot.ai.tariffs", "ai:plans")));
        } else if (passes != null && passes.salesOpen()) {
            menu.keyboardRow(new InlineKeyboardRow(button(lang, "bot.ai.pass_title", "ai:pass")));
        }
        return menu
                .keyboardRow(new InlineKeyboardRow(button(lang, "bot.subui.open", BotSubscriptionCommands.OPEN)))
                .keyboardRow(new InlineKeyboardRow(
                        button(lang, "bot.settings.title", ExportBot.CB_SETTINGS_OPEN)))
                .keyboardRow(new InlineKeyboardRow(button(lang, "bot.button.feedback", FEEDBACK)))
                .build();
    }

    public InlineKeyboardMarkup subConfirmKeyboard(BotLanguage lang, long subscriptionId) {
        return subConfirmKeyboard(lang, subscriptionId, null);
    }

    public InlineKeyboardMarkup subConfirmKeyboard(BotLanguage lang, long subscriptionId, String token) {
        return InlineKeyboardMarkup.builder()
                .keyboardRow(confirmationRow(lang, subscriptionId, token, ""))
                .build();
    }

    /** Numbers refer to the schedule list in the same message and remain stable across edits. */
    public InlineKeyboardMarkup confirmationChoices(BotLanguage lang, java.util.Map<Long, String> tokens) {
        var keyboard = InlineKeyboardMarkup.builder();
        int number = 0;
        for (var entry : tokens.entrySet()) {
            keyboard.keyboardRow(confirmationRow(lang, entry.getKey(), entry.getValue(), ++number + ". "));
        }
        return keyboard.build();
    }

    static String confirmationAction(long id, String token, boolean archive) {
        return ExportBot.CB_SUB_CONFIRM_PREFIX + (archive ? "a:" : "") + id
                + (token == null ? "" : ":" + token);
    }

    private InlineKeyboardRow confirmationRow(BotLanguage lang, long id, String token, String label) {
        return new InlineKeyboardRow(
                InlineKeyboardButton.builder().text(label + i18n.msg(lang, "bot.button.sub_confirm"))
                        .callbackData(confirmationAction(id, token, false)).build(),
                InlineKeyboardButton.builder().text(label + i18n.msg(lang, "bot.button.sub_archive"))
                        .callbackData(confirmationAction(id, token, true)).build());
    }

    /** Клавиатура выбора языка — 2 кнопки в ряд. Callback {@code lang:<code>}. */
    public InlineKeyboardMarkup languageChoiceKeyboard() {
        return languageChoiceKeyboard(null);
    }

    InlineKeyboardMarkup languageChoiceKeyboard(BotLanguage returnLanguage) {
        InlineKeyboardMarkup.InlineKeyboardMarkupBuilder markup = InlineKeyboardMarkup.builder();
        List<InlineKeyboardButton> row = new ArrayList<>(2);
        for (BotLanguage lang : BotLanguage.allActive()) {
            row.add(InlineKeyboardButton.builder()
                    .text(lang.getDisplayName())
                    .callbackData(ExportBot.CB_LANG_PREFIX + lang.getCode())
                    .build());
            if (row.size() == 2) {
                markup.keyboardRow(new InlineKeyboardRow(row));
                row = new ArrayList<>(2);
            }
        }
        if (!row.isEmpty()) {
            markup.keyboardRow(new InlineKeyboardRow(row));
        }
        if (returnLanguage != null) {
            markup.keyboardRow(new InlineKeyboardRow(button(returnLanguage, "bot.button.back", ExportBot.CB_SETTINGS_OPEN)));
        }
        return markup.build();
    }

    private InlineKeyboardButton button(BotLanguage lang, String msgKey, String callbackData) {
        return InlineKeyboardButton.builder()
                .text(i18n.msg(lang, msgKey))
                .callbackData(callbackData)
                .build();
    }
}
